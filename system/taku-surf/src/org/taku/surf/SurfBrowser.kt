package org.taku.surf

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Display
import android.webkit.WebSettings
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject

internal data class SurfLease(
    val threadId: String, val turnId: String, val screenKey: String, val generation: String,
    val allocationId: String, val controlRevision: Long, val displayId: Int, val userId: Int,
) {
    val pageOwner: String get() = "$allocationId/$controlRevision/$turnId"

    fun sameAllocation(other: SurfLease): Boolean = allocationId == other.allocationId &&
        threadId == other.threadId && screenKey == other.screenKey && generation == other.generation &&
        displayId == other.displayId && userId == other.userId

    companion object {
        fun parse(json: JSONObject): SurfLease {
            json.fields("threadId", "turnId", "screenKey", "generation", "allocationId", "controlRevision", "displayId", "userId")
            return SurfLease(json.string("threadId"), json.string("turnId"), json.string("screenKey"),
                json.string("generation"), json.string("allocationId"), json.natural("controlRevision"),
                json.idNumber("displayId"), json.idNumber("userId"))
        }

        private fun JSONObject.idNumber(key: String): Int = natural(key).also {
            if (it > Int.MAX_VALUE) surfInvalid("$key is out of range")
        }.toInt()
    }
}

internal class SurfBrowser private constructor(private val context: Context) {
    private data class Binding(val lease: SurfLease, val host: SurfActivity)
    private data class Access(val host: SurfActivity?, val lease: SurfLease?, val guard: () -> Unit)
    private data class Launch(val sessionId: String, val guard: () -> Unit, val reply: SurfReply)

    private val main = Handler(Looper.getMainLooper())
    private val store = SurfStore(context)
    private val targets = mutableMapOf<String, SurfTarget>()
    private val apps = mutableMapOf<String, SurfWebApp>()
    private val hosts = linkedSetOf<SurfActivity>()
    private val lost = mutableSetOf<String>()
    private val launches = mutableMapOf<String, Launch>()
    private val bindings = mutableMapOf<String, Binding>()
    private val admissions = mutableMapOf<String, Binding>()
    private val revoked = mutableMapOf<String, Long>()
    private val pageOwners = mutableMapOf<String, MutableSet<SurfLease>>()
    private val cancelledTurns = mutableSetOf<Pair<String, String>>()
    private val initial = mutableListOf<() -> Unit>()
    private var loaded = false
    private var storageFailure = false
    private var state = SurfState()
    private val webApps by lazy { surfWebApps(context) }
    private val defaultUserAgent get() = WebSettings.getDefaultUserAgent(context)
    private val effectiveUserAgent get() = state.override ?: defaultUserAgent

    init {
        store.read { result ->
            result.onSuccess { state = it }.onFailure { storageFailure = true }
            loaded = true
            val waiting = initial.toList()
            initial.clear()
            waiting.forEach { it() }
        }
    }

    fun call(method: String, args: JSONObject, host: SurfActivity? = null, lease: SurfLease? = null,
             live: () -> Unit = {}, reply: SurfReply) {
        ready {
            deliver(reply) {
                live()
                requireStorage()
                val admitted = lease?.let { admit(it) }
                val access = Access(admitted?.host ?: host, lease) {
                    live()
                    if (admitted != null) requireAdmission(admitted)
                }
                val guardedReply: SurfReply = { result ->
                    deliver(reply) {
                        access.guard()
                        reply(result)
                    }
                }
                execute(method, args, access, guardedReply)
            }
        }
    }

    fun revoke(allocation: String, revision: Long?, turn: String?) {
        if (turn != null) {
            cancelledTurns.add(allocation to turn)
        } else {
            revoked[allocation] = maxOf(revoked[allocation] ?: -1L, revision ?: Long.MAX_VALUE)
            bindings.values.removeAll { it.lease.allocationId == allocation && it.lease.controlRevision <= revoked.getValue(allocation) }
            admissions[allocation]?.let {
                if (it.lease.controlRevision <= revoked.getValue(allocation)) admissions.remove(allocation)
            }
            if (revision == null) {
                cancelledTurns.removeAll { it.first == allocation }
                ready { endAllocation(allocation) }
            }
        }
        pageOwners[allocation]?.let { owners ->
            val matching = owners.filter {
                if (turn != null) it.turnId == turn else it.controlRevision <= revoked.getValue(allocation)
            }
            for (owner in matching) {
                targets.values.toList().forEach { it.page.revoke(owner.pageOwner) }
                owners.remove(owner)
            }
            if (owners.isEmpty()) pageOwners.remove(allocation)
        }
    }

    fun attach(host: SurfActivity, launchToken: String?, externalUrl: String?, restoreId: String?) {
        hosts.add(host)
        ready {
            if (host !in hosts) return@ready
            val launch = launchToken?.let { launches.remove(it) }
            val reply = launch?.reply ?: host::onCommand
            deliver(reply) {
                requireStorage()
                if (launch != null) {
                    launch.guard()
                    showHere(launch.sessionId, host, launch.guard, reply)
                } else if (externalUrl != null) {
                    openNew(surfUrl(externalUrl, allowBareHost = false), null, Access(host, null) {}, reply)
                } else if (host.selectedId == null) {
                    val selected = restoreId ?: state.activeId.takeIf { host.displayId == Display.DEFAULT_DISPLAY }
                    if (selected != null && state.sessions.any { it.id == selected } &&
                        hosts.none { it !== host && it.selectedId == selected }) {
                        showHere(selected, host, {}, reply)
                    }
                }
            }
        }
    }

    fun detach(host: SurfActivity) {
        hosts.remove(host)
        bindings.values.removeAll { it.host === host }
        admissions.values.filter { it.host === host }.forEach { releaseAdmission(it.lease) }
        targets.values.filter { it.host === host }.forEach { destroy(it) }
    }

    /**
     * The window that held [lease]'s admission is gone (back with no history, recreation). Its
     * admission and page access end, but the revision is not fenced: the Broker still holds Surf
     * for that screen, and opening Surf there again admits the same lease. Revocation fences.
     */
    private fun releaseAdmission(lease: SurfLease) {
        admissions.remove(lease.allocationId)
        pageOwners[lease.allocationId]?.let { owners ->
            owners.filter { it.controlRevision <= lease.controlRevision }.forEach { owner ->
                targets.values.toList().forEach { it.page.revoke(owner.pageOwner) }
                owners.remove(owner)
            }
            if (owners.isEmpty()) pageOwners.remove(lease.allocationId)
        }
    }

    /**
     * [allocation] ended for good. Its agent's sessions would otherwise stay invisible to every
     * later agent yet count toward the session limit: close them, except any the user is viewing
     * on the main display, which become ordinary sessions.
     */
    private fun endAllocation(allocation: String) {
        val owned = state.sessions.filter { it.agentAllocation == allocation }
        if (owned.isEmpty()) return
        // The allocation's own screen is going away; only a window on the main display keeps one.
        val viewed = owned.filter { session ->
            hosts.any { it.displayId == Display.DEFAULT_DISPLAY && it.selectedId == session.id }
        }.mapTo(HashSet()) { it.id }
        val closed = owned.map { it.id }.filterNot(viewed::contains).toSet()
        val remaining = state.sessions.mapNotNull { session ->
            when {
                session.id in closed -> null
                session.id in viewed -> session.copy(agentAllocation = null)
                else -> session
            }
        }
        val active = if (state.activeId in closed) remaining.maxByOrNull { it.usedAt }?.id else state.activeId
        commit(state.copy(sessions = remaining, activeId = active)) { }
        closed.forEach(::discardSession)
        hosts.forEach { host ->
            if (host.selectedId in closed) host.select(null, null)
            host.refreshTabs()
        }
    }

    /**
     * Sessions the allocation's agent created stay its own across Surf restarts, windows and
     * revisions: an admitted lease sees them again, so it can always list and close them.
     */
    private fun rebind(admitted: Binding) {
        for (session in state.sessions) {
            if (session.agentAllocation != admitted.lease.allocationId) continue
            val current = bindings[session.id]
            if (current == null || current.lease != admitted.lease || current.host !== admitted.host)
                bindings[session.id] = admitted
        }
    }

    fun currentTarget(host: SurfActivity): SurfTarget? = targets[host.selectedId]
    fun webAppChrome(host: SurfActivity): SurfWebApp? {
        val session = state.sessions.find { it.id == host.selectedId } ?: return null
        return if (!session.browserChrome) apps[session.webAppId]?.takeIf { it.kind == "pwa" } else null
    }

    fun targetChanged(target: SurfTarget) {
        if (target.host.selectedId == target.sessionId) target.host.refreshChrome()
    }

    fun pageUpdated(target: SurfTarget, title: String?, recoverable: String? = null) {
        if (targets[target.sessionId] !== target) return
        val old = session(target.sessionId)
        val next = old.copy(title = title ?: old.title, recoverableUrl = recoverable ?: old.recoverableUrl,
            initialUrl = old.initialUrl.takeIf { recoverable == null })
        if (old != next) replace(next)
        targetChanged(target)
    }

    fun checkAppScope(target: SurfTarget, url: String) {
        val session = session(target.sessionId)
        val app = apps[session.webAppId] ?: return
        if (app.kind == "pwa" && !session.browserChrome && !app.contains(url)) {
            replace(session.copy(browserChrome = true))
            targetChanged(target)
        }
    }

    fun rendererGone(target: SurfTarget) {
        if (targets[target.sessionId] !== target) return
        lost.add(target.sessionId)
        destroy(target, rendererGone = true)
        target.host.refreshChrome()
    }

    private fun execute(method: String, args: JSONObject, access: Access, reply: SurfReply) {
        if (access.lease != null && method !in scopedMethods) surfFail("UNKNOWN_METHOD", "Unknown scoped method")
        when (method) {
            "capabilities" -> {
                args.fields()
                val webView = WebView.getCurrentWebViewPackage()
                val methods = JSONArray(cdpMethods.toList())
                reply.ok(JSONObject().put("protocol", "taku.surf.cdp/1").put("methods", methods)
                    .putNullable("webViewPackage", webView?.packageName).putNullable("webViewVersion", webView?.versionName)
                    .put("runtimeEvaluate", SurfPage.evaluationSupported())
                    .put("documentStartScripts", SurfPage.documentStartSupported())
                    .put("webAppMetadata", SurfPage.metadataSupported()))
            }
            "settings/read" -> { args.fields(); reply.ok(settings()) }
            "settings/set" -> {
                args.fields("userAgentOverride")
                val override = validateUserAgent(args.opt("userAgentOverride"))
                commit(state.copy(override = override)) { result ->
                    reply(result.map { settings() })
                }
                hosts.forEach { it.refreshSettings() }
            }
            "sessions/list" -> { args.fields(); reply.ok(sessionList(access)) }
            "sessions/create" -> {
                args.fields("url")
                create(if (args.has("url")) surfUrl(args.string("url")) else null, null, access, reply)
            }
            "sessions/show" -> {
                args.fields("sessionId")
                show(scopedSession(args.string("sessionId"), access).id, access, reply)
            }
            "sessions/close" -> {
                args.fields("sessionId")
                close(scopedSession(args.string("sessionId"), access), access, reply)
            }
            "sessions/closeAll" -> {
                args.fields()
                closeAll(access, reply)
            }
            "sessions/navigate", "sessions/back", "sessions/forward", "sessions/reload" -> {
                if (method == "sessions/navigate") args.fields("sessionId", "url") else args.fields("sessionId")
                val session = scopedSession(args.string("sessionId"), access)
                val target = targets[session.id]
                val url = if (method == "sessions/navigate") surfUrl(args.string("url")) else null
                if (method == "sessions/reload" && target == null && session.id in lost) {
                    show(session.id, access, reply)
                } else {
                    navigation(target ?: surfFail("DISPLAY_REQUIRED", "Show the session first"), method, url)
                    reply.ok(accepted(session.id))
                }
            }
            "sessions/showBrowserChrome" -> {
                args.fields("sessionId")
                val session = scopedSession(args.string("sessionId"), access)
                replace(session.copy(browserChrome = true)) { result ->
                    reply(result.map { accepted(session.id) })
                }
                targets[session.id]?.let { targetChanged(it) }
            }
            "cdp/send" -> cdp(args, access, reply)
            "scripts/list" -> {
                args.fields("targetId")
                reply.ok(target(args.string("targetId"), access).page.scripts())
            }
            "webapps/inspect" -> {
                args.fields("sessionId", "documentId")
                val session = scopedSession(args.string("sessionId"), access)
                val document = args.string("documentId")
                val target = targets[session.id] ?: surfFail("TARGET_GONE", "Page target is gone")
                requireDocument(target, document)
                val url = target.url ?: surfFail("DOCUMENT_NOT_READY", "Open a website first")
                webApps.inspect(session.id, document, url, session.title, target.page, access.lease?.allocationId,
                    registerPageOwner(access.lease), {
                    access.guard()
                    requireDocument(target, document)
                }, reply)
            }
            "webapps/install" -> {
                args.fields("candidateId")
                webApps.install(args.string("candidateId"), access.lease?.allocationId, { id, document, origin ->
                    isScoped(id, access) && targets[id]?.let {
                        it.documentId == document && it.url?.let(::surfOrigin) == origin
                    } == true
                }, access.guard, reply)
            }
            "webapps/list" -> { args.fields(); webApps.list(reply) }
            "webapps/remove" -> { args.fields("webAppId"); webApps.remove(args.string("webAppId"), reply) }
            "webapps/open" -> {
                args.fields("webAppId")
                webApps.lookup(args.string("webAppId")) { result ->
                    deliver(reply) {
                        access.guard()
                        val app = result.getOrThrow()
                        apps[app.id] = app
                        openNew(app.startUrl, app, access, reply)
                    }
                }
            }
            else -> surfFail("UNKNOWN_METHOD", "Unknown Surf method")
        }
    }

    private fun cdp(args: JSONObject, access: Access, reply: SurfReply) {
        args.fields("targetId", "documentId", "request")
        val request = args.objectArg("request")
        request.fields("id", "method", "params")
        val id = request.opt("id")
        if (id !is Int && id !is Long) surfInvalid("CDP id must be an integer")
        val method = request.string("method")
        val cdpReply: SurfReply = { result ->
            val response = JSONObject().put("id", id)
            result.fold({ response.put("result", it) }, { error ->
                val failure = error as? SurfError ?: SurfError("INTERNAL_ERROR", "Page operation failed")
                val code = when (failure.code) {
                    "UNKNOWN_METHOD" -> -32601
                    "INVALID_ARGUMENT" -> -32602
                    else -> -32000
                }
                response.put("error", JSONObject().put("code", code).put("message", failure.message)
                    .put("data", JSONObject().put("code", failure.code)))
            })
            reply.ok(response)
        }
        deliver(cdpReply) {
            if (method !in cdpMethods) surfFail("UNKNOWN_METHOD", "Unsupported CDP method")
            val params = if (request.has("params")) request.objectArg("params") else JSONObject()
            if (method == "Target.getTargets") {
                args.fields("request")
                params.fields()
                val list = JSONArray()
                state.sessions.forEach { session ->
                    val target = targets[session.id]
                    if (target != null && isScoped(session.id, access)) {
                        list.put(JSONObject().put("targetId", target.id).put("type", "page")
                            .put("url", target.url.orEmpty()).put("title", session.title.orEmpty()))
                    }
                }
                cdpReply.ok(JSONObject().put("targetInfos", list))
            } else {
                val target = target(args.string("targetId"), access)
                val document = if (args.has("documentId")) args.string("documentId") else null
                if (document != null) requireDocument(target, document)
                when (method) {
                    "Page.navigate" -> {
                        params.fields("url")
                        navigation(target, "sessions/navigate", surfUrl(params.string("url")))
                        cdpReply.ok(JSONObject().put("frameId", target.id))
                    }
                    "Page.reload" -> {
                        params.fields()
                        navigation(target, "sessions/reload", null)
                        cdpReply.ok(JSONObject())
                    }
                    "Page.getNavigationHistory" -> { params.fields(); cdpReply.ok(target.history()) }
                    else -> {
                        if (method == "Runtime.evaluate" || method == "Page.addScriptToEvaluateOnNewDocument") {
                            requireDocument(target, document ?: surfInvalid("documentId is required"))
                        }
                        target.page.send(method, document, params, registerPageOwner(access.lease), {
                            access.guard()
                            if (targets[target.sessionId] !== target) surfFail("TARGET_GONE", "Page target is gone")
                            if (document != null) requireDocument(target, document)
                        }, cdpReply)
                    }
                }
            }
        }
    }

    private fun registerPageOwner(lease: SurfLease?): String? = lease?.let {
        pageOwners.getOrPut(it.allocationId) { mutableSetOf() }.add(it)
        it.pageOwner
    }

    private fun ready(block: () -> Unit) {
        if (loaded) block() else initial.add(block)
    }

    private fun requireStorage() {
        if (storageFailure) surfFail("STORAGE_UNAVAILABLE", "Surf storage could not be read")
    }

    private fun settings(): JSONObject {
        val default = defaultUserAgent
        return JSONObject().putNullable("userAgentOverride", state.override)
            .put("effectiveUserAgent", state.override ?: default).put("defaultUserAgent", default)
    }

    private fun session(id: String): SurfSession = state.sessions.find { it.id == id }
        ?: surfFail("SESSION_NOT_FOUND", "Session does not exist")

    private fun scopedSession(id: String, access: Access): SurfSession {
        if (!isScoped(id, access)) surfFail("SESSION_NOT_FOUND", "Session does not exist in this allocation")
        return session(id)
    }

    private fun isScoped(id: String, access: Access): Boolean {
        val lease = access.lease ?: return true
        val binding = bindings[id] ?: return false
        return binding.host === access.host && binding.lease.sameAllocation(lease) &&
            binding.lease.controlRevision == lease.controlRevision &&
            (targets[id]?.host?.let { it === binding.host } ?: true)
    }

    private fun target(id: String, access: Access): SurfTarget = targets.values.find {
        it.id == id && isScoped(it.sessionId, access)
    } ?: surfFail("TARGET_GONE", "Page target is gone")

    private fun requireDocument(target: SurfTarget, document: String) {
        if (targets[target.sessionId] !== target) surfFail("TARGET_GONE", "Page target is gone")
        if (target.documentId != document) surfFail("STALE_DOCUMENT", "Document changed")
        if (target.status != "ready") surfFail("DOCUMENT_NOT_READY", "Document is not ready")
    }

    private fun admit(lease: SurfLease): Binding {
        // Android's UID space reserves 100,000 UIDs for each user.
        if (lease.userId != Process.myUid() / 100_000) surfFail("PERMISSION_DENIED", "Android user mismatch")
        if (lease.displayId == Display.DEFAULT_DISPLAY) surfFail("DISPLAY_REQUIRED", "A dedicated Surf display is required")
        requireLeaseFence(lease)
        val previous = admissions[lease.allocationId]
        if (previous != null) {
            if (!previous.lease.sameAllocation(lease) || lease.controlRevision < previous.lease.controlRevision) {
                surfFail("SCREEN_CHANGED", "Screen allocation changed")
            }
            if (lease.controlRevision > previous.lease.controlRevision) {
                revoke(lease.allocationId, previous.lease.controlRevision, null)
            }
        }
        val host = hosts.lastOrNull { it.displayId == lease.displayId && it.shown }
            ?: surfFail("DISPLAY_REQUIRED", "Open Surf on the allocated display first")
        if (previous != null && previous.host !== host) surfFail("SCREEN_CHANGED", "Surf Activity changed")
        return Binding(lease, host).also {
            admissions[lease.allocationId] = it
            rebind(it)
        }
    }

    private fun requireLeaseFence(lease: SurfLease) {
        if (lease.controlRevision <= (revoked[lease.allocationId] ?: -1L) ||
            (lease.allocationId to lease.turnId) in cancelledTurns) {
            surfFail("SCREEN_AGENT_PAUSED", "Screen execution was revoked")
        }
    }

    private fun requireAdmission(binding: Binding) {
        val lease = binding.lease
        requireLeaseFence(lease)
        val current = admissions[lease.allocationId]
        if (current == null || current.lease != lease || current.host !== binding.host ||
            binding.host !in hosts || !binding.host.shown || binding.host.displayId != lease.displayId) {
            surfFail("SCREEN_CHANGED", "Surf Activity or screen allocation changed")
        }
    }

    private fun sessionList(access: Access): JSONObject {
        val list = JSONArray()
        val active = if (access.lease == null) state.activeId else access.host?.selectedId?.takeIf { isScoped(it, access) }
        state.sessions.forEach { session ->
            if (!isScoped(session.id, access)) return@forEach
            val target = targets[session.id]
            val history = target?.view?.copyBackForwardList()
            list.put(JSONObject().put("sessionId", session.id).putNullable("webAppId", session.webAppId)
                .putNullable("url", if (target == null) session.recoverableUrl ?: session.initialUrl else target.url)
                .putNullable("recoverableUrl", session.recoverableUrl).putNullable("title", session.title)
                .put("lastUsedAt", session.usedAt).put("browserChrome", session.browserChrome)
                .putNullable("targetId", target?.id).putNullable("documentId", target?.documentId)
                .putNullable("displayId", target?.host?.displayId).putNullable("appliedUserAgent", target?.appliedUserAgent)
                .put("status", target?.status ?: if (session.id in lost) "failed" else "dormant")
                .putNullable("error", target?.failure ?: "Renderer exited".takeIf { session.id in lost })
                .put("canGoBack", history != null && history.currentIndex > 0)
                .put("canGoForward", history != null && history.currentIndex + 1 < history.size))
        }
        return JSONObject().putNullable("activeSessionId", active).put("sessions", list)
    }

    private fun create(url: String?, app: SurfWebApp?, access: Access, reply: SurfReply) {
        if (state.sessions.size >= 32) surfFail("SESSION_LIMIT", "Close a session before creating another")
        val session = SurfSession(newSurfId(), null, url, null, System.currentTimeMillis(), app?.id, app?.kind != "pwa",
            access.lease?.allocationId)
        access.lease?.let { bindings[session.id] = Binding(it, checkNotNull(access.host)) }
        commit(state.copy(sessions = state.sessions + session)) { result ->
            reply(result.map { JSONObject().put("sessionId", session.id) })
        }
    }

    private fun openNew(url: String?, app: SurfWebApp?, access: Access, reply: SurfReply) {
        create(url, app, access) { result ->
            deliver(reply) {
                access.guard()
                show(result.getOrThrow().getString("sessionId"), access, reply,
                    separateTask = app?.kind == "pwa" && access.lease == null)
            }
        }
    }

    private fun show(id: String, access: Access, reply: SurfReply, separateTask: Boolean = false) {
        access.guard()
        val host = access.host ?: targets[id]?.host?.takeIf { it.shown } ?:
            hosts.lastOrNull { it.displayId == Display.DEFAULT_DISPLAY && it.shown }
        if (host != null && !separateTask) {
            showHere(id, host, access.guard, reply)
            return
        }
        val launchId = newSurfId()
        val display = host?.displayId ?: Display.DEFAULT_DISPLAY
        val launchMode = if (separateTask) Intent.FLAG_ACTIVITY_MULTIPLE_TASK else Intent.FLAG_ACTIVITY_SINGLE_TOP
        val intent = Intent(context, SurfActivity::class.java).setAction(SurfActivity.SHOW_SESSION)
            .putExtra(SurfActivity.LAUNCH_TOKEN, launchId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or launchMode)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(display)
        if (!context.getSystemService(ActivityManager::class.java)
                .isActivityStartAllowedOnDisplay(context, display, intent)) {
            surfFail("DISPLAY_REQUIRED", "Android cannot launch Surf on the display")
        }
        launches[launchId] = Launch(id, access.guard, reply)
        try {
            context.startActivity(intent, options.toBundle())
        } catch (_: SecurityException) {
            launches.remove(launchId)
            surfFail("DISPLAY_REQUIRED", "Android disallowed the Surf launch")
        }
        main.postDelayed({
            launches.remove(launchId)?.reply?.invoke(Result.failure(SurfError("TIMEOUT", "Surf did not confirm visibility")))
        }, 5000)
    }

    private fun showHere(id: String, host: SurfActivity, guard: () -> Unit, reply: SurfReply) {
        val session = session(id)
        val other = targets[id]?.host
        if (other != null && other !== host && other.shown && other.selectedId == id) {
            surfFail("DISPLAY_REQUIRED", "Session is shown on another display")
        }
        if (session.webAppId != null && session.webAppId !in apps && !session.browserChrome) {
            webApps.lookup(session.webAppId) { result ->
                deliver(reply) {
                    guard()
                    result.onSuccess { apps[it.id] = it }
                    select(id, host, guard, reply)
                }
            }
        } else {
            select(id, host, guard, reply)
        }
    }

    private fun select(id: String, host: SurfActivity, guard: () -> Unit, reply: SurfReply) {
        guard()
        if (host !in hosts) surfFail("DISPLAY_REQUIRED", "Surf Activity is unavailable")
        val session = session(id)
        var target = targets[id]
        if (target?.host != null && target.host !== host) {
            destroy(target)
            target = null
        }
        val isNew = target == null
        if (target == null) target = newTarget(session.id, host)
        target.lastUsed = android.os.SystemClock.elapsedRealtime()
        lost.remove(id)
        host.showBrowser()
        host.select(id, target)
        replace(session.copy(usedAt = System.currentTimeMillis()), activeId = id) { result ->
            deliver(reply) {
                result.getOrThrow()
                host.confirmShown(id, guard, reply)
            }
        }
        if (isNew) target.load(session.recoverableUrl ?: session.initialUrl)
    }

    private fun newTarget(id: String, host: SurfActivity): SurfTarget {
        if (targets.size >= 3) {
            val evict = targets.values.filterNot { it.host.shown && it.host.selectedId == it.sessionId }
                .minByOrNull { it.lastUsed } ?: surfFail("TARGET_LIMIT", "Every browser target is in the foreground")
            destroy(evict)
        }
        return SurfTarget(id, host, effectiveUserAgent, this).also { targets[id] = it }
    }

    private fun destroy(target: SurfTarget, rendererGone: Boolean = false) {
        targets.remove(target.sessionId)
        target.destroy(rendererGone)
    }

    private fun discardSession(id: String) {
        targets[id]?.let { destroy(it) }
        bindings.remove(id)
        lost.remove(id)
    }

    private fun closeAll(access: Access, reply: SurfReply) {
        val (closed, remaining) = state.sessions.partition { isScoped(it.id, access) }
        val ids = closed.mapTo(HashSet(closed.size)) { it.id }
        val receipt = JSONObject().put("status", "closed").put("closedCount", ids.size)
        if (ids.isEmpty()) {
            reply.ok(receipt)
            return
        }
        val active = if (state.activeId in ids) remaining.maxByOrNull { it.usedAt }?.id else state.activeId
        commit(state.copy(sessions = remaining, activeId = active)) { result -> reply(result.map { receipt }) }
        ids.forEach(::discardSession)
        hosts.forEach { host ->
            if (host.selectedId in ids) host.select(null, null)
            host.refreshTabs()
        }
    }

    private fun close(session: SurfSession, access: Access, reply: SurfReply) {
        val id = session.id
        val affected = hosts.filter { it.selectedId == id }
        discardSession(id)
        affected.forEach { it.select(null, null) }
        val remaining = state.sessions.filterNot { it.id == id }
        val next = if (state.activeId == id) affected.firstOrNull()?.let { host ->
            remaining.lastOrNull { candidate ->
                hosts.none { it.selectedId == candidate.id } &&
                    (bindings[candidate.id]?.host?.let { it === host } ?: (host.displayId == Display.DEFAULT_DISPLAY))
            }
        } else null
        val active = if (state.activeId == id) next?.id ?: remaining.maxByOrNull { it.usedAt }?.id else state.activeId
        commit(state.copy(sessions = remaining, activeId = active)) { result ->
            if (result.isSuccess && next != null) {
                affected.firstOrNull()?.let { host ->
                    deliver(host::onCommand) {
                        access.guard()
                        if (host.selectedId == null) showHere(next.id, host, access.guard, host::onCommand)
                    }
                }
            }
            reply(result.map { JSONObject().put("sessionId", id).put("status", "closed") })
        }
    }

    private fun navigation(target: SurfTarget, method: String, url: String?) {
        target.lastUsed = android.os.SystemClock.elapsedRealtime()
        when (method) {
            "sessions/navigate" -> {
                checkAppScope(target, checkNotNull(url))
                target.load(url)
            }
            "sessions/back" -> target.go(-1)
            "sessions/forward" -> target.go(1)
            "sessions/reload" -> {
                if (target.appliedUserAgent == effectiveUserAgent) {
                    target.reload()
                } else {
                    val session = session(target.sessionId)
                    val host = target.host
                    destroy(target)
                    val replacement = newTarget(session.id, host)
                    replacement.lastUsed = android.os.SystemClock.elapsedRealtime()
                    if (host.selectedId == session.id) host.select(session.id, replacement)
                    replacement.load(session.recoverableUrl)
                }
            }
        }
    }

    private fun accepted(id: String) = JSONObject().put("sessionId", id).put("status", "accepted")

    private fun replace(session: SurfSession, activeId: String? = state.activeId, complete: (Result<Unit>) -> Unit = {}) {
        commit(state.copy(sessions = state.sessions.map { if (it.id == session.id) session else it }, activeId = activeId), complete)
    }

    private fun commit(next: SurfState, complete: (Result<Unit>) -> Unit) {
        state = next
        store.write(next) { result ->
            complete(result.fold({ Result.success(Unit) }, {
                Result.failure(SurfError("STORAGE_UNAVAILABLE", "Surf changes could not be saved"))
            }))
        }
    }

    companion object {
        private val cdpMethods = setOf("Target.getTargets", "Page.navigate", "Page.reload", "Page.getNavigationHistory",
            "Runtime.evaluate", "Page.addScriptToEvaluateOnNewDocument", "Page.removeScriptToEvaluateOnNewDocument")
        private val scopedMethods = setOf("sessions/list", "sessions/create", "sessions/show", "sessions/close", "sessions/closeAll",
            "sessions/navigate", "sessions/back", "sessions/forward", "sessions/reload", "sessions/showBrowserChrome",
            "cdp/send", "scripts/list", "webapps/inspect", "webapps/install", "webapps/open")
        private var instance: SurfBrowser? = null

        fun get(context: Context): SurfBrowser {
            check(Looper.myLooper() == Looper.getMainLooper())
            return instance ?: SurfBrowser(context.applicationContext).also {
                WebView.setWebContentsDebuggingEnabled(false)
                instance = it
            }
        }
    }
}

internal fun SurfReply.ok(value: JSONObject) = invoke(Result.success(value))

internal inline fun deliver(reply: SurfReply, run: () -> Unit) {
    try {
        run()
    } catch (error: Exception) {
        reply(Result.failure(error))
    }
}

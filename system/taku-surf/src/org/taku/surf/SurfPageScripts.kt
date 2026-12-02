package org.taku.surf

import org.json.JSONObject

internal fun surfDocumentBootstrap(bridge: String, marker: String): String = """
    (() => {
      if (window !== window.top || !['http:', 'https:'].includes(location.protocol)) return;
      const channel = globalThis[${JSONObject.quote(bridge)}];
      const random = () => Array.from(crypto.getRandomValues(new Uint8Array(16)),
          byte => byte.toString(16).padStart(2, '0')).join('');
      const identity = random();
      const token = random();
      const marker = ${JSONObject.quote(marker)};
      Object.defineProperty(globalThis, marker, {value: token});
      const publish = () => {
        if (!document.documentElement) return false;
        document.documentElement.setAttribute(marker, identity);
        return true;
      };
      if (!publish()) {
        const observer = new MutationObserver(() => { if (publish()) observer.disconnect(); });
        observer.observe(document, {childList: true});
      }
      const connect = () => channel.postMessage('ready:' + identity + ':' + token);
      connect();
      window.addEventListener('pageshow', event => { if (event.persisted) connect(); });
      ${SURF_METADATA_HANDLER}
    })();
""".trimIndent()

private const val SURF_METADATA_HANDLER = """
      const fetchResource = fetch.bind(globalThis);
      const stringify = JSON.stringify;
      const parse = JSON.parse;
      const send = channel.postMessage.bind(channel);
      const encode64 = btoa.bind(globalThis);
      const origin = location.origin;
      const text = value => typeof value === 'string' ? value.trim().slice(0, 512) : '';
      const url = (value, base) => {
        if (typeof value !== 'string' || !value.trim()) return null;
        try {
          const result = new URL(value, base);
          return result.protocol === 'https:' && result.origin === origin && !result.username &&
            !result.password && result.href.length <= 4096 ? result : null;
        } catch (_) { return null; }
      };
      const read = async (target, limit, credentials, signal) => {
        if (!target) throw new Error('UNSAFE_URL');
        const response = await fetchResource(target.href, {
          mode: 'same-origin', credentials, redirect: 'follow', signal,
        });
        const finalUrl = url(response.url, target.href);
        if (!response.ok || !finalUrl || !response.body) throw new Error('UNREADABLE');
        const declared = Number(response.headers.get('content-length'));
        if (declared > limit) throw new Error('TOO_LARGE');
        const reader = response.body.getReader();
        const parts = [];
        let length = 0;
        try {
          while (true) {
            const next = await reader.read();
            if (next.done) break;
            length += next.value.length;
            if (length > limit) throw new Error('TOO_LARGE');
            parts.push(next.value);
          }
        } catch (error) {
          reader.cancel().catch(() => {});
          throw error;
        } finally { reader.releaseLock(); }
        const bytes = new Uint8Array(length);
        let offset = 0;
        for (const part of parts) { bytes.set(part, offset); offset += part.length; }
        return [finalUrl, bytes];
      };
      const base64 = bytes => {
        const parts = [];
        for (let offset = 0; offset < bytes.length; offset += 8192) {
          parts.push(String.fromCharCode(...bytes.subarray(offset, offset + 8192)));
        }
        return encode64(parts.join(''));
      };
      const inspect = async signal => {
        if (location.protocol !== 'https:') return {manifestReason: 'HTTPS_REQUIRED'};
        const documentUrl = url(document.URL, document.baseURI);
        const link = document.querySelector('link[rel~="manifest" i][href]');
        if (!link) return {manifestReason: 'MANIFEST_NOT_FOUND'};
        const target = url(link.getAttribute('href'), document.baseURI);
        if (!documentUrl || !target) return {manifestReason: 'MANIFEST_URL_UNSAFE'};
        let manifestUrl, bytes, manifest;
        try {
          [manifestUrl, bytes] = await read(target, 64 * 1024,
              link.crossOrigin === 'use-credentials' ? 'include' : 'same-origin', signal);
        } catch (error) {
          return {manifestReason: error.message === 'TOO_LARGE' ? 'MANIFEST_TOO_LARGE' : 'MANIFEST_UNREADABLE'};
        }
        try { manifest = parse(new TextDecoder('utf-8', {fatal: true}).decode(bytes)); }
        catch (_) { return {manifestReason: 'MANIFEST_INVALID'}; }
        if (!manifest || typeof manifest !== 'object' || Array.isArray(manifest)) {
          return {manifestReason: 'MANIFEST_INVALID'};
        }
        const name = text(manifest.name) || text(manifest.short_name);
        if (!name) return {manifestReason: 'MANIFEST_NAME_MISSING'};
        const start = url(manifest.start_url, manifestUrl) || documentUrl;
        const id = url(manifest.id, start.origin + '/') || new URL(start.href);
        id.hash = '';
        const scope = url(manifest.scope, manifestUrl);
        const effectiveScope = scope && start.pathname.startsWith(scope.pathname) ? scope : new URL('.', start);
        effectiveScope.search = '';
        effectiveScope.hash = '';
        const installed = {manifestUrl: manifestUrl.href, name, startUrl: start.href,
            scope: effectiveScope.href, identity: id.href, iconReason: 'ICON_NOT_FOUND'};
        const icons = Array.isArray(manifest.icons) ? manifest.icons : [];
        let attempts = 0;
        for (const icon of icons) {
          const iconUrl = url(icon && icon.src, manifestUrl);
          if (!iconUrl) continue;
          if (++attempts > 4) break;
          try {
            const [finalUrl, image] = await read(iconUrl, 512 * 1024, 'same-origin', signal);
            if (image.length === 0) continue;
            return {...installed, iconReason: null, iconUrl: finalUrl.href, icon: base64(image)};
          } catch (error) {
            installed.iconReason = error.message === 'TOO_LARGE' ? 'ICON_TOO_LARGE' : 'ICON_UNREADABLE';
          }
        }
        return installed;
      };
      channel.addEventListener('message', async event => {
        let request;
        try { request = parse(event.data); } catch (_) { return; }
        if (!request || request.token !== token || typeof request.inspect !== 'string' ||
            !/^[a-f0-9-]{36}$/.test(request.inspect)) return;
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), 5000);
        try {
          const payload = await inspect(controller.signal);
          send(stringify({...payload, request: request.inspect, token}));
        } catch (_) {
          send(stringify({manifestReason: 'MANIFEST_UNREADABLE', request: request.inspect, token}));
        } finally { clearTimeout(timer); }
      });
"""

internal fun surfEvaluationScript(marker: String, token: String, expression: String): String = """
    (() => {
      const marker = ${JSONObject.quote(marker)};
      if (globalThis[marker] !== ${JSONObject.quote(token)} || window !== window.top) return {status:'stale'};
      const limit = 32768;
      const encoder = new TextEncoder();
      const oversized = Symbol();
      const unsupported = Symbol();
      const bound = value => encoder.encode(value).length <= limit;
      let evaluated;
      try { evaluated = (0, eval)(${JSONObject.quote(expression)}); }
      catch (error) {
        let message;
        try { message = String(error); } catch (_) { message = 'JavaScript threw an exception'; }
        return {status:'exception', message:message.slice(0, 1024)};
      }
      const seen = new Set();
      let remaining = limit;
      const spend = count => { if ((remaining -= count) < 0) throw oversized; };
      const copy = (value, depth) => {
        switch (typeof value) {
          case 'string':
            if (value.length > limit || !bound(value)) throw oversized;
            spend(encoder.encode(value).length + 2);
            return value;
          case 'number':
            if (!Number.isFinite(value)) throw unsupported;
            spend(1);
            return value;
          case 'boolean': spend(1); return value;
          case 'object': if (value === null) { spend(1); return null; } break;
          default: throw unsupported;
        }
        if (depth >= 64 || seen.has(value)) throw unsupported;
        seen.add(value);
        try {
          if (Array.isArray(value)) {
            if (value.length > limit) throw oversized;
            const array = [];
            for (let index = 0; index < value.length; ++index) {
              const descriptor = Object.getOwnPropertyDescriptor(value, index);
              if (!descriptor || !Object.hasOwn(descriptor, 'value')) throw unsupported;
              array.push(copy(descriptor.value, depth + 1));
            }
            return array;
          }
          const proto = Object.getPrototypeOf(value);
          if (proto !== Object.prototype && proto !== null) throw unsupported;
          const object = Object.create(null);
          for (const key of Object.keys(value)) {
            if (key.length > limit) throw oversized;
            spend(encoder.encode(key).length + 2);
            const descriptor = Object.getOwnPropertyDescriptor(value, key);
            if (!descriptor || !Object.hasOwn(descriptor, 'value')) throw unsupported;
            object[key] = copy(descriptor.value, depth + 1);
          }
          return object;
        } finally { seen.delete(value); }
      };
      try {
        const result = {type:typeof evaluated};
        if (evaluated !== undefined) {
          result.value = copy(evaluated, 0);
          if (evaluated === null) result.subtype = 'null';
          if (Array.isArray(evaluated)) result.subtype = 'array';
        }
        const envelope = {status:'ok', response:{result}};
        return bound(JSON.stringify(envelope)) ? envelope : {status:'large'};
      } catch (error) {
        return {status:error === oversized ? 'large' : 'unsupported'};
      }
    })()
""".trimIndent()

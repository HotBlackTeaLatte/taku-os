// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONArray
import org.json.JSONObject

/** `audio.session.open` parameters for a typed [AudioRequest]; every field the engine reads from it is carried. */
fun audioOpenParams(request: AudioRequest): JSONObject = JSONObject().put("purpose",request.purpose).put("language",request.language).put("profileId",request.profileId).put("voiceId",request.voiceId).put("speed",request.speed).apply {
    if(request.interruptible)put("interruptible",true)
    if(request.purpose=="LIVE_TALK") {
        put("muted",request.muted)
        if(request.history.isNotEmpty())put("history",JSONArray().apply{request.history.forEach{put(JSONObject().put("role",it.role).put("text",it.text))}})
        // The video source chosen earlier in the conversation; absent applies the engine default.
        request.video?.let{put("video",it)}
    }
    if(request.purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE"))put("targetLanguage",request.targetLanguage).put("targetPackage",request.targetPackage).put("output",request.output).put("originalAudio",request.originalAudio)
    if(request.purpose=="CALL_TRANSLATE")put("outgoingProfileId",request.outgoingProfileId).put("outgoingVoiceId",request.outgoingVoiceId).put("outgoingSpeed",request.outgoingSpeed)
}

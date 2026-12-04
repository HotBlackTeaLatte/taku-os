// SPDX-License-Identifier: Apache-2.0
// Host fakes: only what LiveAudioIo touches. AudioManager can reorder callbacks, drop a device between
// reading the list and selecting it, and accept a selection before applying it.
package android.util
object Log { fun i(tag:String,message:String)=0; fun w(tag:String,message:String)=0 }

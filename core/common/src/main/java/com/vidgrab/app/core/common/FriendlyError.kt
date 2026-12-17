package com.vidgrab.app.core.common

/** Maps raw exceptions to plain English the user can act on. Technical detail stays in logs. */
object FriendlyError {
    fun message(error: Throwable?, fallback: String = "Something went wrong. Please try again."): String {
        val raw = (error?.message ?: "").lowercase()
        return when {
            raw.isBlank() -> fallback
            listOf("unknownhost", "unable to resolve host", "no internet", "network is unreachable", "failed to connect", "connection refused").any { it in raw } ->
                "No internet connection. Check your connection and try again."
            listOf("timeout", "timed out", "socketexception", "connection reset", "broken pipe").any { it in raw } ->
                "The connection timed out. Please try again."
            listOf("private video", "this video is private", "sign in to confirm", "login required", "members-only", "age-restricted", "age restricted").any { it in raw } ->
                "This video is private or needs sign-in, so it can't be opened here."
            listOf("video unavailable", "has been removed", "no longer available", "not available in your country", "blocked in your country", "copyright").any { it in raw } ->
                "This video is no longer available."
            listOf("unsupported url", "invalid url", "no suitable extractor", "unable to extract").any { it in raw } ->
                "This link isn't supported. Check the link and try again."
            listOf("no space", "storage full", "enospc", "not enough space").any { it in raw } ->
                "Your storage is full. Free up some space and try again."
            listOf("permission denied", "eacces", "operation not permitted").any { it in raw } ->
                "VidGrab doesn't have permission for that. Check app permissions in Settings."
            listOf("http error 403", "403 forbidden").any { it in raw } ->
                "The site refused this request. It may need sign-in — try again later."
            listOf("http error 404", "404 not found").any { it in raw } ->
                "That page or video could not be found."
            listOf("http error 429", "too many requests", "rate limit").any { it in raw } ->
                "Too many requests right now. Wait a moment and try again."
            listOf("http error 5", "server error", "bad gateway", "service unavailable").any { it in raw } ->
                "The site is having problems right now. Please try again later."
            else -> fallback
        }
    }
}

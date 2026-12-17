package com.lume.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

class JmComicEngineFailureTest {
    @Test
    fun unwrapsClientInitializationFutureWrappers() {
        val cause = IllegalStateException("domain initialization failed")
        val wrapped = CompletionException(ExecutionException(cause))

        assertSame(cause, unwrapJmClientFailure(wrapped))
    }

    @Test
    fun errorDetailsRedactUrlQueriesAndCredentialLikeValues() {
        val detail = safeJmErrorDetails(
            "Initialization failed at https://api.example.test/v1?token=hidden&other=value password=secret",
        )

        assertEquals(
            "Initialization failed at https://api.example.test/v1?[redacted] password=[redacted]",
            detail,
        )
    }
}

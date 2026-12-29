package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.reach.NotAsked
import io.github.felixclements.ownwave.reach.Why
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.ConnectException

class ApiCallTest {
    @Test fun `nobody reads what Java says, or an address`() = runTest {
        suspend fun says(e: Exception) = apiCall<Unit> { throw e }.exceptionOrNull()!!.message
        assertEquals("The server did not answer. Try again.", says(ConnectException("Failed to connect to ownwave.example/192.0.2.1:443")))
        assertEquals(Why.SERVER_AWAY.text, says(NotAsked(Why.SERVER_AWAY)))
        assertEquals("As written", says(ApiException("As written")))
    }

    @Test fun `a change that did not go out says why`() = runTest {
        suspend fun says(e: Exception) = apiCall<Unit> { throw e }.exceptionOrNull()!!.whyNoAnswer()
        assertEquals("there is no connection", says(NotAsked(Why.NO_NETWORK)))
        assertEquals("\"Only downloads\" is on", says(NotAsked(Why.ONLY_DOWNLOADS)))
        assertEquals("the server cannot be reached", says(NotAsked(Why.SERVER_AWAY)))
        assertEquals("the server cannot be reached", says(ConnectException("Connection refused")))
    }
}

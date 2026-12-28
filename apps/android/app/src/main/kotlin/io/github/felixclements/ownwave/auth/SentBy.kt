package io.github.felixclements.ownwave.auth

/**
 * Marks a request that only [session] may make, with an OkHttp tag. [AuthInterceptor] does not send it
 * when somebody else has signed in meanwhile, or nobody is.
 */
class SentBy(val session: Session) {
    /** Whether the last request got as far as the server: its answer can be lost then. */
    @Volatile var reached = false
}

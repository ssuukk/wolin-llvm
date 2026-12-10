package pl.qus.wolin.sema

open class SemaException(message: String, val line: Int? = null) : Exception(message)

/**
 * A type argument does not satisfy its type parameter's bound. A distinct
 * type so overload resolution can discard the failing candidate instead of
 * aborting the whole call.
 */
class BoundException(message: String, line: Int?) : SemaException(message, line)

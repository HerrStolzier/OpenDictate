package app.opendictate.android.core

/**
 * Structural token guard inspired by Hex 1.0.6 H1 policy:
 * never autocorrect URLs, emails, file paths, code identifiers, CLI flags,
 * handles, versions, or ALL-CAPS acronyms.
 */
object TokenPolicy {
    private val urlOrDomainRegex = Regex("^(?:https?://|\\w+(?:\\.\\w+)+/\\S*)", RegexOption.IGNORE_CASE)
    private val emailRegex = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    private val pathSuffixRegex = Regex("(?:^/|/|\\\\\\w|\\.[a-z0-9]{1,5}$)", RegexOption.IGNORE_CASE)
    private val camelCaseRegex = Regex("[a-z][A-Z]|[A-Z]{2,}[a-z]")
    private val versionRegex = Regex("^v?\\d+\\.\\d+(?:\\.\\d+)?(?:-[a-z0-9.]+)?$", RegexOption.IGNORE_CASE)

    fun shouldSkipAutocorrect(token: String): Boolean {
        if (token.isBlank()) return true
        if (token.startsWith("@") || token.startsWith("#") || token.startsWith("--")) return true
        if ('_' in token || '=' in token || '/' in token || '\\' in token) return true
        if (urlOrDomainRegex.matches(token) || emailRegex.matches(token) || versionRegex.matches(token)) return true
        if (pathSuffixRegex.containsMatchIn(token) && '.' in token) return true
        if (camelCaseRegex.containsMatchIn(token)) return true
        val letters = token.filter { it.isLetter() }
        if (letters.length >= 2 && letters.all { it.isUpperCase() }) return true
        return false
    }
}

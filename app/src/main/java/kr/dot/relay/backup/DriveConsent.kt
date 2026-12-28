package kr.dot.relay.backup

/** Drive-only token held in process memory, never persisted or printed. */
class DriveConsent private constructor(token: String) {
    @Volatile private var secret: String? = token
    fun accessToken(): String = secret ?: throw DriveAuthorizationRequired()
    fun disconnect() { secret = null }
    override fun toString(): String = "DriveConsent(redacted)"
    companion object {
        fun accept(token: String?, scopes: Collection<String>): DriveConsent {
            require(scopes.toSet() == setOf(DriveProtocol.SCOPE)) { "Drive-only consent required" }
            if (token.isNullOrBlank() || token.any { it.isWhitespace() }) throw DriveAuthorizationRequired()
            return DriveConsent(token)
        }
    }
}
/** A single writable folder selected from the official Picker. */
class DriveDestination internal constructor(
    private val consent: DriveConsent,
    private val accountId: String,
    val accountEmail: String,
    val folderId: String,
    val folderName: String
) {
    init {
        require(accountId.isNotBlank() && accountEmail.isNotBlank())
        DriveProtocol.id(folderId)
    }
    internal fun binding(): String = accountId
    fun provider(): DriveStorageProvider = DriveStorageProvider(
        accessToken = { consent.accessToken() },
        accountBinding = { accountId }
    )
    fun disconnect() { consent.disconnect() }
    override fun toString(): String = "DriveDestination(redacted)"
}

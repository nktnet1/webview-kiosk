package android.webkit

// The SDK constructor is package-private. Exercise the actual framework callback.
internal class TestWebResourceError(
    private val code: Int,
    private val message: String,
) : WebResourceError() {
    override fun getErrorCode(): Int = code

    override fun getDescription(): CharSequence = message
}

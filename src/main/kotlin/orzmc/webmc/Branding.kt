package orzmc.webmc

/** Host-owned project branding; never reads or modifies the mounted client files. */
internal object Branding {
    const val SVG_PATH = "/branding/icon.svg"
    const val PNG_PATH = "/branding/icon.png"
    const val ICO_PATH = "/favicon.ico"
    const val FAVICON_LINKS = """<link rel="icon" href="/favicon.ico" sizes="16x16 32x32 48x48"><link rel="icon" href="/branding/icon.svg" type="image/svg+xml" sizes="any">"""

    val svg: ByteArray by lazy { read("icon.svg") }
    val png: ByteArray by lazy { read("icon.png") }
    val ico: ByteArray by lazy { read("favicon.ico") }

    private fun read(name: String): ByteArray =
        checkNotNull(Branding::class.java.getResourceAsStream("/branding/$name")) {
            "Missing packaged branding asset: $name"
        }.use { it.readBytes() }
}

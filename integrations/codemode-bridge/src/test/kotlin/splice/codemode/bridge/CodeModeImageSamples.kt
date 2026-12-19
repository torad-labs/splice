package splice.codemode.bridge

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.random.Random

internal const val DARK_PNG =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGNgAAAAAgABSK+kcQAAAABJRU5ErkJggg=="
internal const val LIGHT_PNG =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGP4DwABAQEAsTj2FAAAAABJRU5ErkJggg=="

internal object CodeModeImageSamples {
    const val NOTICE = "[Image omitted: incomplete or invalid image data. Read the original file.]"

    val jpeg = url("jpeg", encoded("jpeg", 16, 16))
    val png = encoded("png", 16, 16)
    val intact = url("png", png)

    // Same bytes as a PNG with its zlib stream packaged in 64 KiB chunks, up to the middle of the first IDAT.
    val excerpt = url(
        "png",
        encoded("png", 840, 650).copyOf(1_455).also {
            check(String(it, 37, 4, Charsets.US_ASCII) == "IDAT")
            ByteBuffer.wrap(it).putInt(33, 65_536)
        },
    )

    fun url(format: String, bytes: ByteArray) = "data:image/$format;base64," + Base64.getEncoder().encodeToString(bytes)

    fun encoded(format: String, width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val random = Random(42)
        repeat(height) { y -> repeat(width) { x -> image.setRGB(x, y, random.nextInt()) } }
        val output = ByteArrayOutputStream()
        check(ImageIO.write(image, format, output))
        return output.toByteArray()
    }
}

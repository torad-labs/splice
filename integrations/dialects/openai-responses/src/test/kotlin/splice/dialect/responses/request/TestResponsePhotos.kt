package splice.dialect.responses.request

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO

internal val testPng = TestResponsePhotos.encode("png")
internal val testJpeg = TestResponsePhotos.encode("jpeg")

internal object TestResponsePhotos {
    val partial get() = testPng.dropLast(16)

    fun encode(format: String, width: Int = 16, height: Int = 16): String = ByteArrayOutputStream().use { bytes ->
        check(ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), format, bytes))
        Base64.getEncoder().encodeToString(bytes.toByteArray())
    }
}

package android.graphics

import java.awt.image.BufferedImage
import java.io.IOException
import java.io.OutputStream
import javax.imageio.ImageIO

class Bitmap private constructor(private val image: BufferedImage) {
    enum class Config { ALPHA_8, RGB_565, ARGB_4444, ARGB_8888 }
    enum class CompressFormat { PNG }

    constructor() : this(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB))

    fun getWidth(): Int = image.width
    fun getHeight(): Int = image.height

    fun setPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
        image.setRGB(x, y, width, height, pixels, offset, stride)
    }

    fun compress(format: CompressFormat, quality: Int, output: OutputStream): Boolean = try {
        ImageIO.write(image, format.name, output)
    } catch (_: IOException) {
        false
    }

    companion object {
        @JvmStatic fun createBitmap(width: Int, height: Int, config: Config): Bitmap =
            Bitmap(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB))
    }
}

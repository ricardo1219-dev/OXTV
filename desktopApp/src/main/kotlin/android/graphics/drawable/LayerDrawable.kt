package android.graphics.drawable

class LayerDrawable(private val layers: Array<Drawable>) : Drawable() {
    fun getNumberOfLayers(): Int = layers.size
    fun getDrawable(index: Int): Drawable = layers[index]
}

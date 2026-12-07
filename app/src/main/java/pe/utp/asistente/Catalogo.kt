package pe.utp.asistente

import android.content.Context
import org.json.JSONObject
import kotlin.math.roundToLong

/** Catálogo local (assets/catalogo.json): clase del modelo -> nombre en español y precio estimado por kilo. */
class Catalogo(context: Context) {
    data class Item(val nombre: String, val precioKg: Double?)

    private val items = HashMap<String, Item>()

    init {
        val texto = context.assets.open("catalogo.json").bufferedReader().use { it.readText() }
        val prods = JSONObject(texto).getJSONObject("productos")
        for (clave in prods.keys()) {
            val o = prods.getJSONObject(clave)
            items[clave] = Item(o.getString("nombre"), if (o.has("precio_kg")) o.getDouble("precio_kg") else null)
        }
    }

    fun claves(): Set<String> = items.keys
    fun item(clase: String): Item? = items[clase]

    companion object {
        /** 4.5 -> "4 soles con 50 céntimos" (para que la voz lo lea bien). */
        fun precioHablado(p: Double): String {
            val cent = (p * 100).roundToLong()
            val soles = cent / 100
            val c = cent % 100
            return if (c == 0L) "$soles soles" else "$soles soles con $c céntimos"
        }
    }
}

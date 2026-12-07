package pe.utp.asistente

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Base de datos SQLite local (compras.db) con los productos que el usuario confirmó:
 *   id (autoincremental) | nombre | precio
 */
class BaseDatos(ctx: Context) : SQLiteOpenHelper(ctx, "compras.db", null, 1) {

    data class Registro(val id: Long, val nombre: String, val precio: Double)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE productos (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "nombre TEXT NOT NULL, " +
                    "precio REAL NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, antes: Int, ahora: Int) {}

    /** Devuelve el id asignado, o -1 si no se pudo guardar. */
    fun insertar(nombre: String, precio: Double): Long {
        val v = ContentValues().apply { put("nombre", nombre); put("precio", precio) }
        return writableDatabase.insert("productos", null, v)
    }

    fun listar(): List<Registro> {
        val r = ArrayList<Registro>()
        readableDatabase.rawQuery("SELECT id, nombre, precio FROM productos ORDER BY id", null).use { c ->
            while (c.moveToNext()) r.add(Registro(c.getLong(0), c.getString(1), c.getDouble(2)))
        }
        return r
    }

    fun total(): Double =
        readableDatabase.rawQuery("SELECT COALESCE(SUM(precio), 0) FROM productos", null).use { c ->
            if (c.moveToFirst()) c.getDouble(0) else 0.0
        }
}

package pe.utp.asistente

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrParseTest {
    @Test fun conSimboloYCentimos() {
        assertEquals(listOf(4.5 to true), Ocr.parsear("S/ 4.50"))
        assertEquals(listOf(12.9 to true), Ocr.parsear("S/.12,90"))
        assertEquals(listOf(12.9 to true), Ocr.parsear("Precio: S/ 12.90 x kg"))
    }
    @Test fun sinSimbolo() = assertEquals(listOf(4.5 to false), Ocr.parsear("4,50"))
    @Test fun soloSoles() = assertEquals(listOf(5.0 to true), Ocr.parsear("S/ 5"))
    @Test fun unDecimal() = assertEquals(listOf(4.5 to true), Ocr.parsear("S/4.5"))
    @Test fun conEspacio() = assertEquals(listOf(4.5 to true), Ocr.parsear("S/ 4 50"))
    @Test fun textoSinPrecio() {
        assertTrue(Ocr.parsear("Leche Gloria 400g").isEmpty())
        assertTrue(Ocr.parsear("20/11/2026").isEmpty())
    }
}

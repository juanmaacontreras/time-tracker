package com.bitacora.timer

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Lo que Inicio espera de acá: tests/fixtures/inicio.json, el mismo archivo que prueba Inicio. */
class InicioContractTest {
    private val contract = JSONObject(File("../tests/fixtures/inicio.json").readText())

    @Test
    fun state() {
        val cases = contract.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val got = InicioProvider.state(c.getJSONObject("data"), c.getLong("today"), c.getLong("now"))
            assertTrue("${c.getString("name")}: $got", c.getJSONObject("state").similar(JSONObject(got.toString())))
        }
    }

    @Test
    fun names() {
        assertEquals(contract.getString("authority"), InicioProvider.AUTHORITY)
        assertEquals(contract.getJSONObject("caller").getString("package"), InicioProvider.INICIO)
        assertEquals(contract.getJSONObject("caller").getString("sha256"), InicioProvider.KEY)
        assertEquals(contract.getJSONObject("changed").getString("broadcast"), InicioProvider.CHANGED)
        val icons = contract.getJSONArray("icons").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertEquals(CategoryIcons.ORDER.toSet() + "", icons.toSet())
    }
}

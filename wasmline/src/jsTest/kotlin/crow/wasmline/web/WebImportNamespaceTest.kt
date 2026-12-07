package crow.wasmline.web

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class WebImportNamespaceTest {
    @Test
    fun `reserved import namespaces are rejected`() {
        assertFailsWith<IllegalArgumentException> {
            WebWasmImportsBuilder().rawFunction("__proto__", "x") { null }
        }
        assertFailsWith<IllegalArgumentException> {
            WebWasmImportsBuilder().rawFunction("constructor", "x") { null }
        }
    }

    @Test
    fun `object prototype names become own namespaces`() {
        val root = WebWasmImportsBuilder().rawFunction("toString", "x") { null }.build()
        val namespace = webObjectReadObject(root, "toString")
        assertNotNull(namespace)
        assertNotNull(webObjectRead(namespace, "x"))
        val polluted: Boolean = js("Object.prototype.toString.hasOwnProperty('x')")
        assertFalse(polluted)
    }
}

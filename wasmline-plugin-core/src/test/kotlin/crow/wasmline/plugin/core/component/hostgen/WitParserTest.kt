package crow.wasmline.plugin.core.component.hostgen

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

class WitParserTest {
    @Test
    fun parsesInlineWorldInterfaces() {
        val root = createTempDirectory("wasmline-inline-wit").toFile()
        try {
            val source = File(root, "world.wit").apply {
                writeText(
                    """
                    package wasmline:service@1.0.0;

                    world plugin {
                      import host: interface {
                        invoke: func(payload: list<u8>) -> list<u8>;
                      }
                      export plugin: interface {
                        invoke: func(payload: list<u8>) -> list<u8>;
                      }
                    }
                    """.trimIndent(),
                )
            }

            val parsed = WitParser.parse(source)

            assertEquals(listOf("host"), parsed.worlds.getValue("plugin").imports)
            assertEquals(listOf("plugin"), parsed.worlds.getValue("plugin").exports)
            assertEquals("invoke", parsed.interfaces.getValue("host").functions.single().name)
            assertEquals("invoke", parsed.interfaces.getValue("plugin").functions.single().name)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun parsesEscapedIdentifiersBodylessResourcesStaticFuncBareResultAndUseRename() {
        val root = createTempDirectory("wasmline-wit-features").toFile()
        try {
            val source = File(root, "world.wit").apply {
                writeText(
                    """
                    package sample:features@1.0.0;

                    interface base {
                      record %type { %record: u32, }
                      resource opaque-handle;
                      resource counter {
                        constructor();
                        create: static func(initial: u32) -> own<counter>;
                        read: func() -> result;
                      }
                    }

                    interface api {
                      use base.{%type as aliased-type};
                      %func: func(input: aliased-type) -> result;
                    }

                    world plugin {
                      export api;
                    }
                    """.trimIndent(),
                )
            }

            val parsed = WitParser.parse(source)
            val base = parsed.interfaces.getValue("base")
            val record = base.types[0] as WitTypeDefinition.Record
            assertEquals("type", record.name)
            assertEquals("record", record.fields.single().name)

            val bodyless = base.types[1] as WitTypeDefinition.Resource
            assertEquals("opaque-handle", bodyless.name)
            assertEquals(null, bodyless.constructor)
            assertEquals(emptyList(), bodyless.methods)

            val counter = base.types[2] as WitTypeDefinition.Resource
            assertEquals(WitFunction.Kind.STATIC_METHOD, counter.methods[0].kind)
            assertEquals("create", counter.methods[0].name)
            assertEquals(WitType.Result(null, null), counter.methods[1].result)

            val api = parsed.interfaces.getValue("api")
            assertEquals(listOf(WitUseItem("type", "aliased-type")), api.uses.single().items)
            assertEquals("func", api.functions.single().name)
            assertEquals(WitType.Result(null, null), api.functions.single().result)
        } finally {
            root.deleteRecursively()
        }
    }
}

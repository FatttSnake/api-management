package top.fatweb.apimanagement.converter.api

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import top.fatweb.apimanagement.entity.api.ApiInterface
import top.fatweb.apimanagement.vo.api.ApiInterfaceVo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * API documentation converter tests
 *
 * @author FatttSnake, fatttsnake@gmail.com
 * @since 1.0.3
 * @see restrictedTo
 */
class ApiDocConverterTests {
    private val mapper = JsonMapper.builder().build()

    @Test
    fun `operations outside the callable interfaces are removed`() {
        val restricted = parse(DOCUMENT).restrictedTo(listOf(interfaceVo("/api/echo/v1/ping", "GET")))

        val paths = restricted.get("paths")
        val ping = paths.get("/api/echo/v1/ping")
        assertTrue(ping.has("get"))
        assertFalse(ping.has("post"))
        assertFalse(paths.has("/api/echo/v1/admin"))
    }

    @Test
    fun `the source document is not modified`() {
        val document = parse(DOCUMENT)

        document.restrictedTo(emptyList())

        assertEquals(2, document.get("paths").properties().size)
    }

    @Test
    fun `interfaces without a path or method expose nothing`() {
        val restricted = parse(DOCUMENT).restrictedTo(
            listOf(interfaceVo(null, "GET"), interfaceVo("/api/echo/v1/ping", null)),
        )

        assertTrue(restricted.get("paths").isEmpty)
    }

    @Test
    fun `a document without paths is returned as is`() {
        val restricted = parse("""{"openapi":"3.1.0"}""").restrictedTo(listOf(interfaceVo("/api/echo/v1/ping", "GET")))

        assertEquals("3.1.0", restricted.get("openapi").asString())
    }

    private fun parse(json: String): JsonNode = mapper.readTree(json)

    private fun interfaceVo(path: String?, method: String?): ApiInterfaceVo = ApiInterface().apply {
        this.path = path
        this.method = method
    }.toResolvedVo(plugin = null)

    private companion object {
        val DOCUMENT = """
            {
              "openapi": "3.1.0",
              "paths": {
                "/api/echo/v1/ping": {
                  "get": {"operationId": "api:echo:v1:ping"},
                  "post": {"operationId": "api:echo:v1:echo"}
                },
                "/api/echo/v1/admin": {
                  "get": {"operationId": "api:echo:v1:admin"}
                }
              }
            }
        """.trimIndent()
    }
}

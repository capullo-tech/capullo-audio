package tech.capullo.audio.snapcast

import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for response decoding: the serializer used to select ServerGetStatusResponse
 * for EVERY request-response, so SetLatency ({"latency":N}) and Stream.Control ("ok") replies —
 * and all error responses — threw instead of decoding (the on-device
 * "Field 'server' is required" / "Expected JsonObject" failures, capullo-audio#1).
 * Decodes through [decodeSnapcastResponse], the exact path [SnapcastControlClient] uses per frame.
 */
class SnapcastJSONRPCResponseTest {

    private fun decode(raw: String): SnapcastJSONRPCResponse = decodeSnapcastResponse(raw)

    @Test
    fun `SetLatency reply decodes as generic success with its result intact`() {
        val response = decode("""{"id":7,"jsonrpc":"2.0","result":{"latency":180}}""")
        val success = response as GenericSuccessResponse
        assertEquals(7, success.id)
        assertEquals(180, success.result.jsonObject["latency"]!!.jsonPrimitive.int)
    }

    @Test
    fun `Stream Control "ok" string reply decodes as generic success`() {
        val response = decode("""{"id":3,"jsonrpc":"2.0","result":"ok"}""")
        val success = response as GenericSuccessResponse
        assertEquals(3, success.id)
        assertEquals("ok", success.result.jsonPrimitive.content)
    }

    @Test
    fun `error reply decodes with code and message`() {
        val response = decode(
            """{"id":4,"jsonrpc":"2.0","error":{"code":-32603,"message":"Internal error"}}""",
        )
        val error = response as SnapcastErrorResponse
        assertEquals(4, error.id)
        assertEquals(-32603, error.error.code)
        assertEquals("Internal error", error.error.message)
    }

    @Test
    fun `error reply with null id decodes`() {
        val response = decode(
            """{"id":null,"jsonrpc":"2.0","error":{"code":-32700,"message":"Parse error"}}""",
        )
        assertNull((response as SnapcastErrorResponse).id)
    }

    @Test
    fun `GetStatus reply still decodes as ServerGetStatusResponse`() {
        val host = """{"arch":"arm64","ip":"192.168.1.2","mac":"00:11:22:33:44:55","name":"oppo","os":"Android"}"""
        val raw = """
            {"id":1,"jsonrpc":"2.0","result":{"server":{
                "groups":[],
                "server":{"host":$host,"snapserver":{"controlProtocolVersion":1,"name":"Snapserver","protocolVersion":1,"version":"0.34.0"}},
                "streams":[]
            }}}
        """.trimIndent()
        val response = decode(raw) as ServerGetStatusResponse
        assertEquals(1, response.id)
        assertEquals("Snapserver", response.result.server.server.snapserver.name)
        assertTrue(response.result.server.groups.isEmpty())
    }

    @Test
    fun `GetStatus reply with unmodeled stream query keys keeps its streams`() {
        val host = """{"arch":"arm64","ip":"192.168.1.2","mac":"00:11:22:33:44:55","name":"oppo","os":"Android"}"""
        val query = """{"chunk_ms":"20","codec":"flac","controlscript":"meta_mpd.py","dryout_ms":"2000","mode":"create","name":"default","sampleformat":"48000:16:2"}"""
        val raw = """
            {"id":2,"jsonrpc":"2.0","result":{"server":{
                "groups":[],
                "server":{"host":$host,"snapserver":{"controlProtocolVersion":1,"name":"Snapserver","protocolVersion":1,"version":"0.34.0"}},
                "streams":[{"id":"default","properties":{},"status":"playing","uri":{
                    "fragment":"","host":"","path":"/tmp/snapfifo","query":$query,"raw":"pipe:///tmp/snapfifo","scheme":"pipe"}}]
            }}}
        """.trimIndent()
        val response = decode(raw) as ServerGetStatusResponse
        assertEquals("default", response.result.server.streams.single().id)
    }

    /**
     * The stream address is the one the in-process snapserver of lib-snapcast-android v0.35.0
     * reported on a phone (2026-12-05): no `dryout_ms`, no `mode`. While both were required the
     * reply did not decode and the apps showed no client at all.
     */
    @Test
    fun `GetStatus reply of the in-process server keeps its clients`() {
        val host = """{"arch":"arm64-v8a","ip":"","mac":"","name":"phone","os":"Android 15"}"""
        val query = """{"chunk_ms":"20","codec":"pcm","idle_threshold":"10000","name":"CapulloTube","sampleformat":"48000:16:2"}"""
        val client = """
            {"config":{"instance":1,"latency":150,"name":"","volume":{"muted":false,"percent":100}},
            "connected":true,"host":$host,"id":"02:00:00:aa","lastSeen":{"sec":1,"usec":2},
            "snapclient":{"name":"Snapclient","protocolVersion":2,"version":"0.34.0"}}
        """.trimIndent()
        val raw = """
            {"id":3,"jsonrpc":"2.0","result":{"server":{
                "groups":[{"clients":[$client],"id":"g","muted":false,"name":"","stream_id":"CapulloTube"}],
                "server":{"host":$host,"snapserver":{"controlProtocolVersion":1,"name":"Snapserver","protocolVersion":1,"version":"0.34.0"}},
                "streams":[{"id":"CapulloTube","properties":{},"status":"playing","uri":{
                    "fragment":"","host":"","path":"/CapulloTube","query":$query,
                    "raw":"jni:///CapulloTube?chunk_ms=20&codec=pcm&idle_threshold=10000&name=CapulloTube&sampleformat=48000%3A16%3A2","scheme":"jni"}}]
            }}}
        """.trimIndent()
        val response = decode(raw) as ServerGetStatusResponse
        val only = response.result.server.groups.single().clients.single()
        assertEquals("02:00:00:aa", only.id)
        assertEquals(150, only.config.latency)
        assertEquals("jni", response.result.server.streams.single().uri.scheme)
    }

    @Test
    fun `notifications still route through the method-based selector`() {
        val response = decode(
            """{"jsonrpc":"2.0","method":"Client.OnLatencyChanged","params":{"id":"abc","latency":5}}""",
        )
        val notification = response as ClientOnLatencyChanged
        assertEquals("abc", notification.params.clientId)
        assertEquals(5, notification.params.latency)
    }

    /** The client JSON and the two notifications as the fork's snapserver sends them
     *  (capullo-tech/snapcast #9, `doc/json_rpc_api/control.md`). */
    @Test
    fun `a client's state and channel decode, and a client without them reads as before`() {
        val host = """{"arch":"arm64-v8a","ip":"","mac":"","name":"phone","os":"Android 15"}"""
        fun client(id: String, config: String, state: String) = """
            {"config":{"instance":1,"latency":0,"name":"",$config"volume":{"muted":false,"percent":100}},
            "connected":true,"host":$host,"id":"$id","lastSeen":{"sec":1,"usec":2},
            "snapclient":{"name":"Snapclient","protocolVersion":2,"version":"0.34.0"}$state}
        """.trimIndent()
        val reporting = client("a", """"channel":"left",""", ""","state":{"outputVolume":0,"output":{"type":"bluetooth","name":"Guer"}}""")
        // Whatever a client sent is kept by the server: values of another type read as none.
        val odd = client("b", "", ""","state":{"outputVolume":"loud","output":7,"more":[1]}""")
        val raw = """
            {"id":3,"jsonrpc":"2.0","result":{"server":{
                "groups":[{"clients":[$reporting,${client("c", "", "")},$odd],"id":"g","muted":false,"name":"","stream_id":"s"}],
                "server":{"host":$host,"snapserver":{"controlProtocolVersion":1,"name":"Snapserver","protocolVersion":1,"version":"0.34.0"}},
                "streams":[]
            }}}
        """.trimIndent()
        val (a, c, b) = (decode(raw) as ServerGetStatusResponse).result.server.groups.single().clients

        assertEquals("left", a.config.channel)
        assertEquals(DeviceState(outputVolume = 0, outputType = DeviceState.BLUETOOTH, outputName = "Guer"), a.deviceState)
        assertEquals("", c.config.channel)
        assertNull(c.state)
        assertEquals(DeviceState(), c.deviceState)
        assertEquals(DeviceState(), b.deviceState)
    }

    @Test
    fun `the state and channel notifications decode`() {
        val state = decode(
            """{"jsonrpc":"2.0","method":"Client.OnStateChanged","params":{"id":"abc","state":{"outputVolume":40,"output":{"type":"speaker"}}}}""",
        ) as ClientOnStateChanged
        assertEquals("abc", state.params.clientId)
        assertEquals(DeviceState(outputVolume = 40, outputType = DeviceState.SPEAKER), DeviceState.from(state.params.state))

        val channel = decode(
            """{"jsonrpc":"2.0","method":"Client.OnChannelChanged","params":{"id":"abc","channel":"right"}}""",
        ) as ClientOnChannelChanged
        assertEquals("abc", channel.params.clientId)
        assertEquals("right", channel.params.channel)
    }
}

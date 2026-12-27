package com.l2dchat.core.tools

import com.l2dchat.core.context.RoutingKey
import com.l2dchat.core.llm.LlmClient
import com.l2dchat.core.llm.LlmGenerationConfig
import com.l2dchat.core.llm.LlmMessage
import com.l2dchat.core.llm.LlmResponse
import com.l2dchat.core.llm.LlmStreamEvent
import com.l2dchat.core.llm.LlmToolCall
import com.l2dchat.core.llm.LlmToolDefinition
import com.l2dchat.core.llm.LlmToolExecutor
import com.l2dchat.core.llm.OpenAiCompatibleClient
import com.l2dchat.core.trigger.Trigger
import com.l2dchat.core.trigger.TriggerPriority
import com.l2dchat.core.trigger.TriggerType
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmReplierTaskGeneratorTest {
    private val routingKey = RoutingKey(contextId = "room-a", agentId = "agent-a")

    @Test
    fun `generator maps llm stream into replier task updates`() {
        val response = LlmResponse(message = LlmMessage.assistant("hello"), model = "fake")
        val client =
                FakeStreamClient(
                        events =
                                listOf(
                                        LlmStreamEvent.TextDelta("he"),
                                        LlmStreamEvent.TextDelta("llo"),
                                        LlmStreamEvent.Completed(response)
                                )
                )
        val generator =
                LlmReplierTaskGenerator(
                        llmClient = client,
                        config = LlmGenerationConfig(model = "fake"),
                        promptBuilder = ReplierPromptBuilder(systemPrompt = "system")
                )

        val updates = runBlocking { generator.generate(request("answer")).toList() }

        assertEquals(
                listOf(
                        ReplierTaskUpdate.TextDelta("he"),
                        ReplierTaskUpdate.TextDelta("llo"),
                        ReplierTaskUpdate.Completed("hello")
                ),
                updates
        )
        assertEquals("fake", client.lastConfig?.model)
        assertTrue(client.lastMessages.first().textContent().contains("system"))
        assertTrue(client.lastMessages.last().textContent().contains("answer"))
    }

    @Test
    fun `generator completes when provider sends DONE and keeps the stream open`() {
        val closeStream = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.close()
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.bufferedWriter().use { stream ->
                stream.appendLine("""data: {"choices":[{"delta":{"content":"hello"},"finish_reason":"stop"}]}""")
                stream.appendLine()
                stream.appendLine("data: [DONE]")
                stream.appendLine()
                stream.flush()
                closeStream.await(15, TimeUnit.SECONDS)
            }
        }
        server.start()

        try {
            val client = OpenAiCompatibleClient("http://127.0.0.1:${server.address.port}/v1", maxRetries = 0)
            val generator =
                    LlmReplierTaskGenerator(
                            llmClient = client,
                            config = LlmGenerationConfig(model = "fake", timeoutMillis = 3_000)
                    )

            val updates = runBlocking { generator.generate(request("answer")).toList() }

            assertEquals(
                    listOf(
                            ReplierTaskUpdate.TextDelta("hello"),
                            ReplierTaskUpdate.Completed("hello")
                    ),
                    updates
            )
        } finally {
            closeStream.countDown()
            server.stop(0)
        }
    }

    @Test
    fun `generator lets task complete from deltas when completion text is blank`() {
        val response = LlmResponse(message = LlmMessage.assistant(""), model = "fake")
        val client =
                FakeStreamClient(
                        events =
                                listOf(
                                        LlmStreamEvent.TextDelta("hello"),
                                        LlmStreamEvent.Completed(response)
                                )
                )
        val generator =
                LlmReplierTaskGenerator(
                        llmClient = client,
                        config = LlmGenerationConfig(model = "fake")
                )

        val updates = runBlocking { generator.generate(request("answer")).toList() }

        assertEquals(listOf(ReplierTaskUpdate.TextDelta("hello")), updates)
    }

    @Test
    fun `generator injects prompt context before streaming`() {
        val response = LlmResponse(message = LlmMessage.assistant("done"), model = "fake")
        val client = FakeStreamClient(events = listOf(LlmStreamEvent.Completed(response)))
        val generator =
                LlmReplierTaskGenerator(
                        llmClient = client,
                        config = LlmGenerationConfig(model = "fake"),
                        promptBuilder = ReplierPromptBuilder(systemPrompt = "system"),
                        contextProvider =
                                object : ReplierPromptContextProvider {
                                    override suspend fun contextFor(
                                            request: ReplierTaskRequest
                                    ): ReplierPromptContext =
                                            ReplierPromptContext(
                                                    personaPrompt = "你是小倩。",
                                                    moodState = "平静"
                                            )
                                }
                )

        runBlocking { generator.generate(request("answer")).toList() }

        assertTrue(client.lastMessages.last().textContent().contains("你是小倩。"))
        assertTrue(client.lastMessages.last().textContent().contains("平静"))
    }

    @Test
    fun `generator ignores stray tool calls and still produces the text reply`() {
        val response = LlmResponse(message = LlmMessage.assistant("hello"), model = "fake")
        val client =
                FakeStreamClient(
                        events =
                                listOf(
                                        LlmStreamEvent.ToolCallStarted(
                                                LlmToolCall(
                                                        id = "call-1",
                                                        name = "replier",
                                                        argumentsJson = "{}"
                                                )
                                        ),
                                        LlmStreamEvent.TextDelta("hello"),
                                        LlmStreamEvent.Completed(response)
                                )
                )
        val generator =
                LlmReplierTaskGenerator(
                        llmClient = client,
                        config = LlmGenerationConfig(model = "fake")
                )

        val updates = runBlocking { generator.generate(request("answer")).toList() }

        // The stray tool call is ignored (no exception); the text reply still completes.
        assertEquals(
                listOf(
                        ReplierTaskUpdate.TextDelta("hello"),
                        ReplierTaskUpdate.Completed("hello")
                ),
                updates
        )
    }

    private fun request(content: String): ReplierTaskRequest =
            ReplierTaskRequest(
                    taskId = "task-1",
                    routingKey = routingKey,
                    trigger =
                            Trigger(
                                    contextId = routingKey.contextId,
                                    agentId = routingKey.agentId,
                                    messageId = "msg-1",
                                    triggerType = TriggerType.MSG,
                                    priority = TriggerPriority.NORMAL,
                                    timestampSeconds = 1.0,
                                    payload = mapOf("text" to "hello")
                            ),
                    thinking = content
            )

    private class FakeStreamClient(
            private val events: List<LlmStreamEvent>
    ) : LlmClient {
        var lastMessages: List<LlmMessage> = emptyList()
        var lastConfig: LlmGenerationConfig? = null

        override suspend fun chatCompletion(
                messages: List<LlmMessage>,
                config: LlmGenerationConfig
        ): LlmResponse = throw UnsupportedOperationException("chatCompletion is not used")

        override fun chatCompletionStream(
                messages: List<LlmMessage>,
                config: LlmGenerationConfig
        ): Flow<LlmStreamEvent> {
            lastMessages = messages
            lastConfig = config
            return events.asFlow()
        }

        override suspend fun chatCompletionWithTools(
                messages: List<LlmMessage>,
                tools: List<LlmToolDefinition>,
                config: LlmGenerationConfig,
                toolExecutor: LlmToolExecutor
        ): LlmResponse = throw UnsupportedOperationException("chatCompletionWithTools is not used")
    }
}

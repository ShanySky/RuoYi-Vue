package com.ruoyi.ai.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.publisher.Flux;
import com.ruoyi.ai.domain.AiModel;
import com.ruoyi.ai.service.AiAgentModelFactory;

class SpringAiAgentRuntimeTest
{
    @Test
    void streamsRealChunksAndWaitsForCompleteToolMessage() throws Exception
    {
        AiAgentModelFactory factory = mock(AiAgentModelFactory.class);
        OpenAiChatModel model = mock(OpenAiChatModel.class);
        AiModel selected = new AiModel();
        selected.setModelId(1L);
        selected.setModelCode("mock");
        selected.setContextWindowTokens(65536);
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("mock").build();
        when(factory.create(eq(1L), anyList(), isNull(), isNull()))
                .thenReturn(new AiAgentModelFactory.ModelRuntime(model, options, selected));
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("provider-id", "function", "server_api_search", "{}");
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(
                response(AssistantMessage.builder().content("正在").build()),
                response(AssistantMessage.builder().content("查询").build()),
                response(AssistantMessage.builder().content("").toolCalls(List.of(call)).build())));

        List<String> deltas = new ArrayList<>();
        AgentRuntimeResult result = new SpringAiAgentRuntime(factory).callStream(
                new AgentRuntimeRequest(1L, null, null, List.of(AgentRuntimeMessage.user("查询")), List.of()), deltas::add);

        assertEquals(List.of("正在", "查询"), deltas);
        assertEquals("正在查询", result.text());
        assertEquals(1, result.toolCalls().size());
        assertEquals("server_api_search", result.toolCalls().get(0).name());
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void interruptCancelsUpstreamSubscription() throws Exception
    {
        AiAgentModelFactory factory = mock(AiAgentModelFactory.class);
        OpenAiChatModel model = mock(OpenAiChatModel.class);
        AiModel selected = new AiModel();
        selected.setModelId(1L);
        selected.setModelCode("mock");
        selected.setContextWindowTokens(65536);
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("mock").build();
        when(factory.create(eq(1L), anyList(), isNull(), isNull()))
                .thenReturn(new AiAgentModelFactory.ModelRuntime(model, options, selected));
        CountDownLatch subscribed = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        when(model.stream(any(Prompt.class))).thenReturn(Flux.<ChatResponse>never()
                .doOnSubscribe(ignored -> subscribed.countDown())
                .doOnCancel(() -> cancelled.set(true)));
        var executor = Executors.newSingleThreadExecutor();
        try
        {
            var future = executor.submit(() -> new SpringAiAgentRuntime(factory).callStream(
                    new AgentRuntimeRequest(1L, null, null, List.of(AgentRuntimeMessage.user("等待")),
                            List.of()), ignored -> { }));
            assertTrue(subscribed.await(3, TimeUnit.SECONDS));
            future.cancel(true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!cancelled.get() && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(cancelled.get(), "停止运行必须取消上游流订阅");
        }
        finally { executor.shutdownNow(); }
    }

    private static ChatResponse response(AssistantMessage message)
    {
        return new ChatResponse(List.of(new Generation(message)));
    }
}

package com.ruoyi.ai.controller;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.ruoyi.ai.dto.AiChatTurnRequest;
import com.ruoyi.ai.dto.AiChatTurnResponse;
import com.ruoyi.ai.service.AiAgentLoopService;
import com.ruoyi.ai.service.AiRunService;
import com.ruoyi.common.core.domain.AjaxResult;
import com.ruoyi.common.exception.ServiceException;
import com.ruoyi.common.utils.SecurityUtils;

@RestController
@RequestMapping("/ai/chat")
public class AiChatController
{
    private static final Logger LOG = LoggerFactory.getLogger(AiChatController.class);
    private final AiAgentLoopService agentLoopService;
    private final AiRunService runs;
    private final ThreadPoolExecutor streams = new ThreadPoolExecutor(8, 8, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(8), new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor();

    public AiChatController(AiAgentLoopService agentLoopService, AiRunService runs)
    {
        this.agentLoopService = agentLoopService;
        this.runs = runs;
    }

    @PostMapping("/turn")
    public AjaxResult turn(@RequestBody AiChatTurnRequest request)
    {
        return AjaxResult.success(agentLoopService.turn(request));
    }

    @PostMapping(value = "/turn/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody AiChatTurnRequest request, HttpServletRequest servletRequest)
    {
        Long userId = SecurityUtils.getUserId();
        var security = SecurityContextHolder.getContext();
        SseEmitter emitter = new SseEmitter(TimeUnit.MINUTES.toMillis(30));
        AtomicReference<Long> runId = new AtomicReference<>();
        AtomicBoolean done = new AtomicBoolean();
        AtomicBoolean disconnected = new AtomicBoolean();
        Runnable cancel = () -> {
            if (done.get() || !disconnected.compareAndSet(false, true)) return;
            Long id = runId.get();
            if (id != null) runs.cancel(id, userId, "CLIENT_DISCONNECT");
        };
        emitter.onCompletion(cancel);
        emitter.onError(error -> cancel.run());
        emitter.onTimeout(cancel);
        ScheduledFuture<?> ping = heartbeat.scheduleAtFixedRate(() -> {
            if (done.get() || disconnected.get()) return;
            try { emitter.send(SseEmitter.event().comment("ping")); }
            catch (Exception error) { cancel.run(); }
        }, 1, 1, TimeUnit.SECONDS);
        try
        {
            streams.execute(() -> {
                ServletRequestAttributes requestAttributes = new ServletRequestAttributes(servletRequest);
                try
                {
                    SecurityContextHolder.setContext(security);
                    RequestContextHolder.setRequestAttributes(requestAttributes);
                    AiChatTurnResponse response = agentLoopService.turn(request, new AiAgentLoopService.StreamListener()
                    {
                        @Override public void started(Long conversationId, Long id)
                        {
                            runId.set(id);
                            if (disconnected.get()) throw new ServiceException("客户端已断开");
                            try { send(emitter, "started", Map.of("conversationId", conversationId, "runId", id)); }
                            catch (UncheckedIOException error) { cancel.run(); throw error; }
                        }
                        @Override public void delta(String text)
                        {
                            if (disconnected.get()) throw new ServiceException("客户端已断开");
                            try { send(emitter, "text_delta", Map.of("text", text)); }
                            catch (UncheckedIOException error) { cancel.run(); throw error; }
                        }
                    });
                    if (disconnected.get()) return;
                    String event = switch (response.getType())
                    {
                        case "MESSAGE" -> "completed";
                        case "TOOL_CALL" -> "tool_call";
                        default -> "run_state";
                    };
                    send(emitter, event, response);
                    done.set(true);
                    emitter.complete();
                }
                catch (Exception error)
                {
                    if (error instanceof UncheckedIOException)
                    {
                        cancel.run();
                    }
                    else if (!disconnected.get())
                    {
                        LOG.warn("流式请求失败，runId={}，类型={}", runId.get(), error.getClass().getSimpleName());
                        if (runId.get() != null) runs.fail(runId.get(), "STREAM_EXECUTION_FAILED");
                        done.set(true);
                        try { send(emitter, "error", Map.of("message", "AI 请求失败，请查看运行状态")); }
                        catch (Exception ignored) { /* 运行已标记失败，客户端可刷新读取状态。 */ }
                        emitter.complete();
                    }
                }
                finally {
                    ping.cancel(false);
                    SecurityContextHolder.clearContext();
                    RequestContextHolder.resetRequestAttributes();
                    requestAttributes.requestCompleted();
                }
            });
        }
        catch (java.util.concurrent.RejectedExecutionException error)
        {
            ping.cancel(false);
            throw new ServiceException("流式请求并发已达上限，请稍后重试");
        }
        return emitter;
    }

    private static void send(SseEmitter emitter, String event, Object data)
    {
        try { emitter.send(SseEmitter.event().name(event).data(data)); }
        catch (IOException error) { throw new UncheckedIOException(error); }
    }

    @PreDestroy public void shutdown() { streams.shutdownNow(); heartbeat.shutdownNow(); }
}

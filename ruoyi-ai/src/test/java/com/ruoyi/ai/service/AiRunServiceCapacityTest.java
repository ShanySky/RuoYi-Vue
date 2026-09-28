package com.ruoyi.ai.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import com.ruoyi.ai.domain.AiRun;
import com.ruoyi.ai.mapper.AiConversationMapper;
import com.ruoyi.ai.mapper.AiPendingToolCallMapper;
import com.ruoyi.ai.mapper.AiRunMapper;
import com.ruoyi.common.exception.ServiceException;

class AiRunServiceCapacityTest
{
    @Test
    void limitsConcurrentCallsPerUserAndWaitsOnlyForFiveSeconds() throws Exception
    {
        verifyLimit(2, ignored -> 1L);
    }

    @Test
    void limitsGlobalConcurrentCalls() throws Exception
    {
        verifyLimit(8, id -> id);
    }

    private void verifyLimit(int capacity, java.util.function.LongFunction<Long> user) throws Exception
    {
        AiRunMapper mapper = mock(AiRunMapper.class);
        RunLifecycleService lifecycle = mock(RunLifecycleService.class);
        when(lifecycle.isRunnable(anyLong())).thenReturn(true);
        when(mapper.selectById(anyLong())).thenAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            AiRun run = new AiRun();
            run.setRunId(id);
            run.setUserId(user.apply(id));
            return run;
        });
        AiRunService service = new AiRunService(mapper, mock(AiConversationMapper.class),
                mock(AiPendingToolCallMapper.class), mock(AiMessageService.class), lifecycle);
        CountDownLatch entered = new CountDownLatch(capacity);
        CountDownLatch release = new CountDownLatch(1);
        var callers = Executors.newFixedThreadPool(capacity);
        List<Future<Long>> active = new ArrayList<>();
        try
        {
            for (long id = 1; id <= capacity; id++)
            {
                long runId = id;
                active.add(callers.submit(() -> service.call(runId, () -> {
                    entered.countDown();
                    release.await();
                    return runId;
                })));
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            long waitingRunId = capacity + 1L;
            long start = System.nanoTime();
            assertThrows(ServiceException.class, () -> service.call(waitingRunId, () -> waitingRunId));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 4500,
                    "容量等待必须有界且不能立即误拒绝");
        }
        finally
        {
            release.countDown();
            for (Future<Long> future : active) assertNotNull(future.get(3, TimeUnit.SECONDS));
            callers.shutdownNow();
            service.shutdown();
        }
    }
}

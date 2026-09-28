package com.ruoyi.ai.runtime;

public interface AgentRuntime
{
    AgentRuntimeResult call(AgentRuntimeRequest request) throws Exception;

    default AgentRuntimeResult callStream(AgentRuntimeRequest request, java.util.function.Consumer<String> delta)
            throws Exception
    {
        AgentRuntimeResult result = call(request);
        if (result.text() != null && !result.text().isEmpty()) delta.accept(result.text());
        return result;
    }
}

package com.ruoyi.ai.workspace;

import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import com.ruoyi.ai.mapper.AiWorkspaceMapper;
import com.ruoyi.ai.server.AiApiCatalog;
import com.ruoyi.ai.server.AiFreshIdentity;
import com.ruoyi.common.exception.ServiceException;

@Service
public class AiWorkspaceAccess
{
    @Value("${ruoyi.ai.workspace.enabled:false}")
    private boolean enabled;
    private final AiWorkspaceMapper policies;
    private final AiFreshIdentity identity;
    public AiWorkspaceAccess(AiWorkspaceMapper policies, AiFreshIdentity identity)
    {
        this.policies = policies;
        this.identity = identity;
    }

    public String authorization()
    {
        if (!enabled) throw new ServiceException("工作空间能力未启用");
        var user = identity.refresh();
        var policy = policies.policy();
        if (policy == null || !policy.enabled() || !(user.getUser().isAdmin() || user.getPermissions().contains("ai:workspace:use")))
            throw new ServiceException("当前用户没有工作空间权限或此能力已关闭");
        return AiApiCatalog.hash(identity.fingerprint(user) + ":workspace:" + policy.revision());
    }

    public boolean enabled() { return enabled; }
}

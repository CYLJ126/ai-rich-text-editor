package com.arte.article.spi;

import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.platform.PlatformChecks;

import java.time.Duration;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 文章专用交付上限
 * <p>
 * 发布、免登录链接和远程导入分别收紧 core 授权，AC3 装配持久化。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public interface ArticleDeliveryPolicy {

    /**
     * 读当前租户上限和空间约束；无法确认则拒绝，不能退回到预检结果。
     */
    EffectiveRules current(Scope scope);

    /**
     * 两级均声明链接规则才启用。最大期限用于有到期链接，无到期另有显式开关。
     */
    record LinkRules(Duration maxLifetime, boolean allowNoExpiry, boolean followLatest) {
        public LinkRules {
            Objects.requireNonNull(maxLifetime, "maxLifetime");
            PlatformChecks.require(maxLifetime.isPositive(), "link maxLifetime must be positive");
        }

        private LinkRules intersect(LinkRules other) {
            Duration shorter = maxLifetime.compareTo(other.maxLifetime) <= 0 ? maxLifetime : other.maxLifetime;
            return new LinkRules(shorter, allowNoExpiry && other.allowNoExpiry, followLatest && other.followLatest);
        }
    }

    /**
     * shareLinks 为空表示该级禁用免登录链接。
     */
    record Rule(long version, boolean publicPublication, boolean publicFollowLatest, LinkRules shareLinks,
                Set<String> remoteImageHosts) {
        public Rule(long version, boolean publicPublication, Set<String> remoteImageHosts) {
            this(version, publicPublication, false, null, remoteImageHosts);
        }

        public Rule {
            PlatformChecks.version(version, "policy version");
            PlatformChecks.require(!publicFollowLatest || publicPublication, "public follow requires publication");
            remoteImageHosts = Set.copyOf(remoteImageHosts);
            for (String host : remoteImageHosts) {
                PlatformChecks.require(host.matches("[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?"),
                        "expected canonical exact host");
            }
        }
    }

    record EffectiveRules(long tenantVersion, long workspaceVersion, boolean publicPublication,
                          boolean publicFollowLatest, LinkRules shareLinks, Set<String> remoteImageHosts) {
        public EffectiveRules {
            remoteImageHosts = Set.copyOf(remoteImageHosts);
        }

        /**
         * 缺任一级规则即关闭该能力；主机上限还需结合公共外发政策和实际网络出口。
         */
        public static EffectiveRules intersect(Rule tenant, Rule workspace) {
            if (tenant == null || workspace == null) return new EffectiveRules(
                    tenant == null ? 0 : tenant.version(), workspace == null ? 0 : workspace.version(),
                    false, false, null, Set.of());
            var hosts = new HashSet<>(tenant.remoteImageHosts());
            hosts.retainAll(workspace.remoteImageHosts());
            LinkRules links = tenant.shareLinks() == null || workspace.shareLinks() == null
                    ? null : tenant.shareLinks().intersect(workspace.shareLinks());
            return new EffectiveRules(tenant.version(), workspace.version(),
                    tenant.publicPublication() && workspace.publicPublication(),
                    tenant.publicFollowLatest() && workspace.publicFollowLatest(), links, hosts);
        }
    }
}

package com.arte.article.spi;

import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.platform.PlatformChecks;

import java.time.Duration;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 查询空间对发布和免登录分享的实际限制。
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
     *
     * @param maxLifetime 有到期时间的分享链接的最长有效期
     * @param allowNoExpiry 是否允许创建无到期时间的链接
     * @param followLatest 是否随文章最新修订更新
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
     *
     * @param version 当前记录的版本
     * @param publicPublication 是否允许公开发布
     * @param publicFollowLatest 是否允许公开发布跟随最新修订
     * @param shareLinks 免登录分享链接规则
     * @param remoteImageHosts 允许导入图片的远程主机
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

    /**
     * 合并租户和空间约束后的实际交付规则。
     *
     * @param tenantVersion      当前租户规则版本
     * @param workspaceVersion   当前空间规则版本
     * @param publicPublication  是否允许公开发布
     * @param publicFollowLatest 是否允许公开发布跟随最新修订
     * @param shareLinks         免登录分享链接规则
     * @param remoteImageHosts   允许导入图片的远程主机
     */
    record EffectiveRules(long tenantVersion, long workspaceVersion, boolean publicPublication,
                          boolean publicFollowLatest, LinkRules shareLinks, Set<String> remoteImageHosts) {
        public EffectiveRules {
            remoteImageHosts = Set.copyOf(remoteImageHosts);
        }

        /**
         * 缺任一级规则即关闭该能力；主机上限还需结合公共外发政策和实际网络出口。
         */
        public static EffectiveRules intersect(Rule tenant, Rule workspace) {
            if (tenant == null || workspace == null) {
                return new EffectiveRules(
                    tenant == null ? 0 : tenant.version(), workspace == null ? 0 : workspace.version(),
                    false, false, null, Set.of());
            }
            HashSet<String> hosts = new HashSet<>(tenant.remoteImageHosts());
            hosts.retainAll(workspace.remoteImageHosts());
            LinkRules links = tenant.shareLinks() == null || workspace.shareLinks() == null
                    ? null : tenant.shareLinks().intersect(workspace.shareLinks());
            return new EffectiveRules(tenant.version(), workspace.version(),
                    tenant.publicPublication() && workspace.publicPublication(),
                    tenant.publicFollowLatest() && workspace.publicFollowLatest(), links, hosts);
        }
    }
}

package com.arte.app.service.home;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import com.arte.app.api.home.WebsiteInfoService;
import com.arte.app.common.constant.WebsiteNewsParamHandler;
import com.arte.app.common.enums.WebsiteResolveTypeEnum;
import com.arte.app.mapper.home.WebsiteInfoMapper;
import com.arte.app.pojo.home.website.NewsVo;
import com.arte.app.pojo.home.website.WebsiteInfoDto;
import com.arte.app.pojo.home.website.WebsiteInfoPo;
import com.arte.app.service.home.website.*;
import com.arte.core.enums.HttpRequestTypeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.exception.BusinessException;
import com.arte.core.serialize.SerializerFactory;
import com.arte.core.utils.crypto.Sm3Util;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonReactiveClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.codec.TypedJsonJackson3Codec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <p>
 * 资讯网站信息 服务实现类
 * </p>
 *
 * @author zhangsc
 * @since 2025-04-12
 */
@Slf4j
@Service
public class WebsiteInfoServiceImpl extends ServiceImpl<WebsiteInfoMapper, WebsiteInfoDto> implements WebsiteInfoService {

    private static final Duration NEWS_TTL = Duration.ofHours(9);
    private static final Duration SITE_REFRESH_DEADLINE = Duration.ofSeconds(15);
    private static final int SITE_CONCURRENCY = 8;
    private static final TypedJsonJackson3Codec SITE_GROUP_CODEC = new TypedJsonJackson3Codec(
            new TypeReference<Set<WebsiteInfoDto>>() {}, SerializerFactory.buildJsonMapperWithoutTypeProperty());
    private static final TypedJsonJackson3Codec NEWS_LIST_CODEC = new TypedJsonJackson3Codec(
            new TypeReference<List<NewsVo>>() {}, SerializerFactory.buildJsonMapperWithoutTypeProperty());

    @Value("${http.proxy.host}")
    private String proxyHost;

    @Value("${http.proxy.port}")
    private int proxyPort;

    @Value("${arte.homepage.website.loadWhenStart:false}")
    private boolean loadWhenStart;

    @Resource
    private RedissonReactiveClient redis;

    @Resource
    private ApplicationContext applicationContext;

    private final Map<String, byte[]> logoMap = Collections.synchronizedMap(new WeakHashMap<>());

    private final AtomicReference<byte[]> defaultLogoReference = new AtomicReference<>();

    private final Map<WebsiteResolveTypeEnum, NewsListParser> parserMap = new HashMap<>();
    private Disposable startupRefresh;

    @Override
    public Mono<List<WebsiteInfoDto>> listByType(WebsiteInfoDto param) {
        String type = param.getType();
        return Mono.defer(() -> redis.<Set<WebsiteInfoDto>>getBucket(getWebsiteTypeKey(type), SITE_GROUP_CODEC).get())
                .flatMapMany(Flux::fromIterable)
                .flatMap(site -> redis.<List<NewsVo>>getBucket(getNewsListKey(site), NEWS_LIST_CODEC).get().map(news -> {
                    site.setNewsList(news);
                    return site;
                }), SITE_CONCURRENCY)
                .collectSortedList(Comparator.comparing(WebsiteInfoPo::getWebsiteOrder));
    }

    @Scheduled(cron = "0 0 0/8 * * ?")
    public Mono<Void> load() {
        return refreshNews().then();
    }

    @Override
    public Mono<Boolean> refreshNews() {
        return Mono.fromCallable(() -> {
                    var query = new QueryWrapper<WebsiteInfoDto>().eq(WebsiteInfoPo.COL_STATUS, StatusEnum.DOING);
                    logoMap.clear();
                    return baseMapper.selectList(query);
                }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(sites -> Flux.fromIterable(sites)
                        .flatMap(this::refreshSite, SITE_CONCURRENCY)
                        .take(SITE_REFRESH_DEADLINE)
                        .collectMultimap(WebsiteInfoDto::getType)
                        .flatMap(groups -> Flux.fromIterable(groups.entrySet())
                                .concatMap(group -> redis.<Set<WebsiteInfoDto>>getBucket(getWebsiteTypeKey(group.getKey()), SITE_GROUP_CODEC)
                                        .set(new HashSet<>(group.getValue()), NEWS_TTL), 1)
                                .then(Mono.fromSupplier(() -> {
                                    int loaded = groups.values().stream().mapToInt(Collection::size).sum();
                                    log.info("新闻加载完成，分组数 {}，成功网站数 {}/{}", groups.size(), loaded, sites.size());
                                    return true;
                                }))));
    }

    private Mono<WebsiteInfoDto> refreshSite(WebsiteInfoDto site) {
        return initialLogoImg(site).then(Mono.fromCallable(() -> getParser(site.getResolveType()).parseNews(site))
                        .subscribeOn(Schedulers.boundedElastic()))
                .filter(CollUtil::isNotEmpty)
                .flatMap(news -> redis.<List<NewsVo>>getBucket(getNewsListKey(site), NEWS_LIST_CODEC)
                        .set(news, NEWS_TTL).thenReturn(site))
                .onErrorResume(failure -> {
                    log.warn("网站新闻刷新失败，id={}, type={}", site.getId(), failure.getClass().getSimpleName());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<byte[]> getLogoImg(WebsiteInfoDto param) {
        String logoKey = Sm3Util.digest(param.getLogoUrl());
        return cachedLogo(logoKey).switchIfEmpty(Mono.defer(() ->
                Mono.fromCallable(() -> getById(param.getId())).subscribeOn(Schedulers.boundedElastic())
                        .flatMap(site -> {
                            param.setLogoUrl(site.getLogoUrl());
                            return initialLogoImg(site).switchIfEmpty(Mono.fromSupplier(() -> {
                                param.setLogoUrl("");
                                return defaultLogoReference.get();
                            }));
                        })));
    }

    private Mono<byte[]> cachedLogo(String logoKey) {
        return Mono.defer(() -> Mono.justOrEmpty(logoMap.get(logoKey))
                .switchIfEmpty(Mono.defer(() ->
                        redis.<byte[]>getBucket(getWebsiteLogoKey(logoKey), ByteArrayCodec.INSTANCE).get())));
    }

    private Mono<byte[]> initialLogoImg(WebsiteInfoDto site) {
        return Mono.defer(() -> {
            String logoKey = Sm3Util.digest(site.getLogoUrl());
            return cachedLogo(logoKey).switchIfEmpty(Mono.defer(() ->
                    Mono.fromCallable(() -> fetchLogo(site)).subscribeOn(Schedulers.boundedElastic())
                            .flatMap(image -> redis.<byte[]>getBucket(getWebsiteLogoKey(logoKey), ByteArrayCodec.INSTANCE)
                                    .set(image).thenReturn(image).doOnNext(saved -> logoMap.put(logoKey, saved)))));
        });
    }

    private byte[] fetchLogo(WebsiteInfoDto site) {
        HttpRequest request = NewsListFetcher.buildHttpRequest(HttpRequestTypeEnum.GET, site.getLogoUrl(),
                site.getLogoRequestHeaders(), StrUtil.EMPTY, site.getProxy(), proxyHost, proxyPort, 10000);
        try (HttpResponse response = request.execute()) {
            if (response.isOk()) return response.bodyBytes();
            log.info("网站 logo 获取失败，id={}, status={}", site.getId(), response.getStatus());
        } catch (Exception failure) {
            log.warn("网站 logo 获取失败，id={}, type={}", site.getId(), failure.getClass().getSimpleName());
        }
        loadDefaultLogo();
        return null;
    }

    @PostConstruct
    private void init() {
        parserMap.put(WebsiteResolveTypeEnum.HTML, applicationContext.getBean(NewsListHtmlParser.class));
        parserMap.put(WebsiteResolveTypeEnum.JSON, applicationContext.getBean(NewsListJsonParser.class));
        parserMap.put(WebsiteResolveTypeEnum.STRING, applicationContext.getBean(NewsListStringParser.class));
        parserMap.put(WebsiteResolveTypeEnum.ESCAPE_STR, applicationContext.getBean(NewsListEscapeStrParser.class));
        if (loadWhenStart) {
            startupRefresh = load().subscribe(ignored -> {}, failure ->
                    log.warn("启动时新闻加载失败，type={}", failure.getClass().getSimpleName()));
        }
    }

    @PreDestroy
    private void cancelStartupRefresh() {
        if (startupRefresh != null) startupRefresh.dispose();
    }

    private NewsListParser getParser(WebsiteResolveTypeEnum resolveType) {
        if (parserMap.containsKey(resolveType)) {
            return parserMap.get(resolveType);
        }
        throw new BusinessException("error.common.parserConfig");
    }

    private static String getWebsiteTypeKey(String key) {
        return WebsiteNewsParamHandler.WEBSITE_TYPE_PREFIX + key;
    }

    private static String getNewsListKey(WebsiteInfoDto websiteInfo) {
        return WebsiteNewsParamHandler.WEBSITE_NEWS_PREFIX + websiteInfo.getName() + "-" + websiteInfo.getModule();
    }

    private static String getWebsiteLogoKey(String logoKey) {
        return WebsiteNewsParamHandler.WEBSITE_LOGO_PREFIX + logoKey;
    }

    private void loadDefaultLogo() {
        if (defaultLogoReference.get() == null) {
            synchronized (this) {
                if (defaultLogoReference.get() == null) {
                    try {
                        // 从静态资源中读取默认logo
                        ClassLoader classLoader = getClass().getClassLoader();
                        try (var inputStream = classLoader.getResourceAsStream("static/WebsiteLogo.png")) {
                            if (inputStream != null) {
                                byte[] bytes = inputStream.readAllBytes();
                                defaultLogoReference.set(bytes);
                            }
                        }
                    } catch (Exception e) {
                        log.error("加载默认 logo 失败", e);
                    }
                }
            }
        }
    }
}

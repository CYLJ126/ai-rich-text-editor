package com.arte.app.service.rbac;

import reactor.core.publisher.Mono;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.arte.app.api.rbac.MenuOperationService;
import com.arte.app.api.rbac.MenuService;
import com.arte.app.mapper.rbac.MenuMapper;
import com.arte.app.pojo.BaseDto;
import com.arte.app.pojo.rbac.MenuDto;
import com.arte.app.pojo.rbac.MenuPo;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.app.pojo.rbac.param.MenuParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.enums.YesOrNoEnum;
import com.arte.core.pojo.PageView;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * <p>
 * 菜单表 服务实现类
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-15
 */
@Slf4j
@Service
public class MenuServiceImpl extends ServiceImpl<MenuMapper, MenuDto> implements MenuService {

    @Resource
    private MenuOperationService menuOperationService;

    @Resource
    private RbacCaches caches;

    @Resource
    private DatabaseClient databaseClient;

    @Override
    public List<MenuDto> listRecursive(MenuDto param) {
        List<MenuDto> list = baseMapper.listRecursive(param);
        if (CollUtil.isEmpty(list)) {
            return Collections.emptyList();
        }
        List<MenuDto> rootList = new ArrayList<>();
        Map<Integer, MenuDto> map = list.stream().collect(Collectors.toMap(MenuDto::getId, Function.identity()));
        list.forEach(item -> {
            if (Objects.isNull(item.getFatherId())) {
                rootList.add(item);
            } else {
                MenuDto parent = map.get(item.getFatherId());
                if (Objects.nonNull(parent)) {
                    if (Objects.isNull(parent.getChildren())) {
                        parent.setChildren(new ArrayList<>());
                    }
                    parent.getChildren().add(item);
                }
            }
        });
        return rootList;
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Boolean addMenu(MenuDto param) {
        boolean created = this.save(param);
        if (created) caches.record(CacheTypeEnum.MENU, CacheTypeEnum.ROLE, CacheTypeEnum.USER);
        return created;
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Boolean updateMenu(MenuDto param) {
        boolean updated = this.updateById(param);
        if (updated) caches.record(CacheTypeEnum.MENU, CacheTypeEnum.ROLE, CacheTypeEnum.USER);
        return updated;
    }

    @Override
    @Transactional(rollbackFor = Throwable.class)
    public Boolean deactivateMenu(MenuParam param) {
        UpdateWrapper<MenuDto> wrapper = new UpdateWrapper<>();
        wrapper.set(MenuPo.COL_STATUS, StatusEnum.CLOSED);
        wrapper.eq(MenuPo.COL_MENU_CODE, param.getMenuCode());
        wrapper.eq(MenuPo.COL_ID, param.getId());
        boolean result = this.update(wrapper);
        if (result) {
            caches.record(CacheTypeEnum.MENU, CacheTypeEnum.ROLE, CacheTypeEnum.USER);
            if (!menuOperationService.deactivateMenuOperation(new MenuOperationParam()
                    .setMenuCodes(Set.of(param.getMenuCode()))
                    .setStatus(StatusEnum.CLOSED))) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                return false;
            }
        }
        return result;
    }

    @Override
    public MenuDto getMenu(MenuParam param) {
        if (CharSequenceUtil.isNotBlank(param.getMenuCode())) {
            return getMenuByCode(param.getMenuCode());
        }
        return this.getOne(getQueryWrapper(param));
    }

    @Override
    public MenuDto getMenuByCode(String menuCode) {
        if (CharSequenceUtil.isBlank(menuCode)) return null;
        return this.getOne(getQueryWrapper(new MenuParam().setMenuCode(menuCode)));
    }

    @Override
    public Mono<MenuDto> getDisplayByCode(String menuCode) {
        if (CharSequenceUtil.isBlank(menuCode)) return Mono.empty();
        var source = databaseClient.sql("""
                        SELECT id, menu_code, menu_name, icon, menu_url, father_id, order_id, status,
                               description, show_flag, row_version, create_by, create_time, update_by, update_time
                        FROM arte_rbac_menu WHERE menu_code = :code ORDER BY order_id LIMIT 2
                        """)
                .bind("code", menuCode)
                .map((row, metadata) -> {
                    var menu = new MenuDto();
                    menu.setId(row.get("id", Integer.class));
                    menu.setMenuCode(row.get("menu_code", String.class));
                    menu.setMenuName(row.get("menu_name", String.class));
                    menu.setIcon(row.get("icon", String.class));
                    menu.setMenuUrl(row.get("menu_url", String.class));
                    menu.setFatherId(row.get("father_id", Integer.class));
                    menu.setOrderId(row.get("order_id", Integer.class));
                    menu.setStatus(StatusEnum.fromValue(row.get("status", Integer.class)));
                    menu.setDescription(row.get("description", String.class));
                    menu.setShowFlag(YesOrNoEnum.fromValue(Integer.parseInt(row.get("show_flag", String.class))));
                    menu.setRowVersion(row.get("row_version", Integer.class));
                    menu.setCreateBy(row.get("create_by", String.class));
                    menu.setCreateTime(row.get("create_time", LocalDateTime.class));
                    menu.setUpdateBy(row.get("update_by", String.class));
                    menu.setUpdateTime(row.get("update_time", LocalDateTime.class));
                    return menu;
                }).one();
        return caches.read(CacheTypeEnum.MENU, menuCode, MenuDto.class, source);
    }

    @Override
    public PageView<MenuDto> selectMenus(MenuParam param) {
        QueryWrapper<MenuDto> queryWrapper = getQueryWrapper(param);
        return this.page(param, queryWrapper);
    }

    private static QueryWrapper<MenuDto> getQueryWrapper(MenuParam param) {
        QueryWrapper<MenuDto> wrapper = new QueryWrapper<>();
        wrapper.eq(Objects.nonNull(param.getId()), MenuPo.COL_ID, param.getId());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getMenuCode()), MenuPo.COL_MENU_CODE, param.getMenuCode());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getMenuName()), MenuPo.COL_MENU_NAME, param.getMenuName());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getMenuUrl()), MenuPo.COL_MENU_URL, param.getMenuUrl());
        wrapper.eq(Objects.nonNull(param.getFatherId()), MenuPo.COL_PARENT_ID, param.getFatherId());
        wrapper.eq(Objects.nonNull(param.getStatus()), MenuPo.COL_STATUS, param.getStatus());
        wrapper.eq(Objects.nonNull(param.getShowFlag()), MenuPo.COL_SHOW_FLAG, param.getShowFlag());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getCreateBy()), BaseDto.COL_CREATE_BY, param.getCreateBy());
        wrapper.ge(Objects.nonNull(param.getCreateTimeFloor()), BaseDto.COL_CREATE_TIME, param.getCreateTimeFloor());
        wrapper.le(Objects.nonNull(param.getCreateTimeCeil()), BaseDto.COL_CREATE_TIME, param.getCreateTimeCeil());
        wrapper.orderByAsc(MenuPo.COL_ORDER_ID);
        return wrapper;
    }
}

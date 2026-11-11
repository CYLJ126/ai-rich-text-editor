package com.arte.core.pojo.collection;

import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.arte.core.constant.platform.PlatformResourceTypes.*;
import static com.arte.core.enums.collection.CollectionMemberOperation.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CollectionMemberChangeTest {

    private final Scope scope = new Scope("tenant", "workspace");
    private final ResourceRef collection = new ResourceRef("tenant", COLLECTION, "collection");
    private final ResourceRef first = new ResourceRef("tenant", ARTICLE, "first");
    private final ResourceRef second = new ResourceRef("tenant", ARTICLE, "second");
    private final CommandMeta meta = new CommandMeta("operation", "trace");

    @Test
    void keepsAdditionOrderAndSkipsExistingOrAlreadyRemovedMembers() {
        var add = new CollectionMemberChange(meta, scope, collection, 5, ADD, List.of(second, first));
        var remove = new CollectionMemberChange(meta, scope, collection, 5, REMOVE, List.of(second, first));

        assertEquals(List.of(second, first), add.membersToChange(List.of()));
        assertEquals(List.of(second), add.membersToChange(List.of(first)));
        assertEquals(List.of(first), remove.membersToChange(List.of(first)));
        assertEquals(List.of(), remove.membersToChange(List.of()));
    }

    @Test
    void reordersOnlySelectedExistingMembersAndRejectsMissingPositions() {
        var reorder = new CollectionMemberChange(meta, scope, collection, 5, REORDER, List.of(second, first));

        assertEquals(List.of(second, first), reorder.membersToChange(List.of(first, second)));
        assertEquals(List.of(), reorder.membersToChange(List.of(second, first)));
        assertThrows(PlatformException.class, () -> reorder.membersToChange(List.of(first)));
        var unselected = new ResourceRef("tenant", ARTICLE, "unselected");
        assertThrows(IllegalArgumentException.class, () -> reorder.membersToChange(List.of(first, unselected)));
    }

    @Test
    void rejectsStaleVersionsAndMembersOutsideTheDeclaredTypeAndTenant() {
        var current = new ResourceCollection(scope, collection, ARTICLE, "Collection", "", 3, 6);
        var stale = new CollectionMemberChange(meta, scope, collection, 5, ADD, List.of(first));
        assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT,
                assertThrows(PlatformException.class, () -> stale.validateAgainst(current)).getCode());

        var model = new ResourceRef("tenant", MODEL, "model");
        var wrongType = new CollectionMemberChange(meta, scope, collection, 6, ADD, List.of(model));
        assertEquals(PlatformErrorCodeEnum.INVALID_ARGUMENT,
                assertThrows(PlatformException.class, () -> wrongType.validateAgainst(current)).getCode());

        var otherTenant = new ResourceRef("other-tenant", ARTICLE, "other");
        assertThrows(IllegalArgumentException.class,
                () -> new CollectionMemberChange(meta, scope, collection, 6, ADD, List.of(otherTenant)));
        assertThrows(IllegalArgumentException.class,
                () -> new CollectionMemberChange(meta, scope, collection, 6, ADD, List.of(first, first)));
    }
}

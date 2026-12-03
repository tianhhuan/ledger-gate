package io.adminplatform.api;

import java.util.Set;

public record Actor(String id, String username, String deptId, boolean superAdmin, String authVersion,
                    long roleLevel, boolean allDepartments, Set<String> departmentIds,
                    Set<String> customDepartmentIds, Set<String> roleIds, Set<String> menuIds, Set<String> permissions) {
    public Actor {
        departmentIds = Set.copyOf(departmentIds);
        customDepartmentIds = Set.copyOf(customDepartmentIds);
        roleIds = Set.copyOf(roleIds);
        menuIds = Set.copyOf(menuIds);
        permissions = Set.copyOf(permissions);
    }

    public boolean permits(String permission) {
        return superAdmin || permissions.contains(permission);
    }

    public boolean seesDepartment(String id) {
        return allDepartments || (id != null && departmentIds.contains(id));
    }

    public boolean seesUser(String userId, String departmentId) {
        return id.equals(userId) || seesDepartment(departmentId);
    }
}

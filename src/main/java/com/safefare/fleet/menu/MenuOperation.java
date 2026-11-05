package com.safefare.fleet.menu;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * Global screen operation: which permission code authorises one operation (READ, CREATE, UPDATE, DELETE, or a
 * business ACTION) on one resource ({@code label}) of a menu item / screen. Maintained by the Safe-Fare Admin.
 */
@Entity
@Table(name = "menu_operations")
public class MenuOperation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "menu_id", nullable = false)
    private Long menuId;

    @Column(nullable = false, length = 10)
    private String operation;

    @Column(name = "permission_code", nullable = false, length = 60)
    private String permissionCode;

    @Column(nullable = false, length = 120)
    private String label;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    protected MenuOperation() {
    }

    public MenuOperation(Long menuId, String operation, String permissionCode, String label, int sortOrder) {
        this.menuId = menuId;
        this.operation = operation;
        this.permissionCode = permissionCode;
        this.label = label;
        this.sortOrder = sortOrder;
    }

    public Long getId() { return id; }
    public Long getMenuId() { return menuId; }
    public String getOperation() { return operation; }
    public String getPermissionCode() { return permissionCode; }
    public String getLabel() { return label; }
    public int getSortOrder() { return sortOrder; }
}

package com.safefare.fleet.menu;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface MenuOperationRepository extends JpaRepository<MenuOperation, Long> {

    @Query("select o from MenuOperation o order by o.menuId, o.sortOrder, o.id")
    List<MenuOperation> findAllOrdered();

    @Query("select o from MenuOperation o where o.menuId = :menuId order by o.sortOrder, o.id")
    List<MenuOperation> findByMenu(Long menuId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from MenuOperation o where o.menuId = :menuId")
    int deleteByMenu(Long menuId);
}

package com.safefare.fleet.menu;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface MenuItemRepository extends JpaRepository<MenuItem, Long> {

    @Query("select m from MenuItem m order by m.sortOrder, m.id")
    List<MenuItem> findAllOrdered();

    boolean existsByParentId(Long parentId);
}

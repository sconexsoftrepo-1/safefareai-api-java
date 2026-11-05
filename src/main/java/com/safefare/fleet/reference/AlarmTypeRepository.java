package com.safefare.fleet.reference;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;

public interface AlarmTypeRepository extends JpaRepository<AlarmType, Integer> {

    long countByIdIn(Collection<Integer> ids);

    @Query("""
            select a from AlarmType a
            where (:category is null or a.category = :category) and (:active is null or a.active = :active)
            order by a.category, a.label
            """)
    List<AlarmType> search(Short category, Boolean active);

    @Query("select a from AlarmType a where a.category in :categories and a.active = true")
    List<AlarmType> findActiveByCategories(Collection<Short> categories);
}

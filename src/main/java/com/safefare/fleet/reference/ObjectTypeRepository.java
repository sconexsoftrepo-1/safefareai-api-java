package com.safefare.fleet.reference;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface ObjectTypeRepository extends JpaRepository<ObjectType, Integer> {

    @Query("select o from ObjectType o where (:category is null or o.category = :category) order by o.category, o.name")
    List<ObjectType> search(Short category);
}

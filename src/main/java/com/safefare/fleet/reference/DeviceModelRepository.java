package com.safefare.fleet.reference;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface DeviceModelRepository extends JpaRepository<DeviceModel, Integer> {

    Optional<DeviceModel> findByName(String name);

    @EntityGraph(attributePaths = "protocols")
    Optional<DeviceModel> findWithProtocolsByName(String name);

    @EntityGraph(attributePaths = "protocols")
    @Query("select m from DeviceModel m order by m.name")
    List<DeviceModel> findAllWithProtocols();
}

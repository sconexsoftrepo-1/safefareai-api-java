package com.safefare.fleet.reference;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Vendor object type (1.7 id/en; the vendor device "vehicleType"). Category 1 car, 2 people, 3 pets, 4 others. */
@Entity
@Table(name = "object_types")
public class ObjectType {

    @Id
    private Integer id;

    @Column(nullable = false, length = 60)
    private String name;

    @Column(nullable = false)
    private short category;

    protected ObjectType() {
    }

    public ObjectType(Integer id, String name, short category) {
        this.id = id;
        this.name = name;
        this.category = category;
    }

    public Integer getId() { return id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public short getCategory() { return category; }
    public void setCategory(short category) { this.category = category; }
}

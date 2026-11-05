package com.safefare.fleet.reference;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Vendor protocol (1.6 protocols[].key / value): 1=808, 2=GT06, 3=V3. */
@Entity
@Table(name = "protocols")
public class Protocol {

    @Id
    private Short code;

    @Column(nullable = false, length = 20)
    private String name;

    protected Protocol() {
    }

    public Protocol(Short code, String name) {
        this.code = code;
        this.name = name;
    }

    public Short getCode() { return code; }
    public String getName() { return name; }
}

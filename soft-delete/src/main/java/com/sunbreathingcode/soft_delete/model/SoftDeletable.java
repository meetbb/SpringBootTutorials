package com.sunbreathingcode.soft_delete.model;

import jakarta.persistence.Column;
import jakarta.persistence.MappedSuperclass;
import lombok.Getter;

import java.time.Instant;

@MappedSuperclass
public abstract class SoftDeletable {

    @Getter
    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Getter
    @Column(name = "deleted_by", length = 100)
    private String deletedBy;

    public void softDelete(String by, Instant at) {
        this.deletedBy = by;
        this.deletedAt = at;
    }
}

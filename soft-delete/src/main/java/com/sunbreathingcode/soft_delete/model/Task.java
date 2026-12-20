package com.sunbreathingcode.soft_delete.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.hibernate.annotations.SQLDelete;
import org.hibernate.annotations.SQLRestriction;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "task")
@SQLDelete(sql = "UPDATE task SET deleted_at = now() WHERE id = ?")
@SQLRestriction("deleted_at IS NULL")
@AllArgsConstructor
public class Task extends SoftDeletable {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Getter
    private UUID id;

    @Getter
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "project_id", nullable = false, updatable = false)
    private Project project;

    @Getter
    @Column(nullable = false, length = 200)
    private String title;

    @Column(nullable = false)
    private boolean done;

    @Getter
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Getter
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Task() {
    }

    public Task(Project project, String title, Instant now) {
        this.project = project;
        this.title = title;
        this.createdAt = now;
        this.updatedAt = now;
        this.done = false;
    }

    public boolean isDone() {
        return done;
    }
}

package com.sunbreathingcode.soft_delete;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end tests through the real controllers, with REAL commits (no @Transactional),
 * so commit-time errors such as the unique index are visible. Every project name starts
 * with PREFIX, and @AfterEach removes those rows from the database.
 */
@SpringBootTest
class SoftDeleteApiTest {

    private static final String PREFIX = "api-test-";

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM task WHERE project_id IN (SELECT id FROM project WHERE name LIKE ?)", PREFIX + "%");
        jdbc.update("DELETE FROM project WHERE name LIKE ?", PREFIX + "%");
    }

    // ---- helpers ----

    private String uniqueName() {
        return PREFIX + UUID.randomUUID();
    }

    private String createProject(String name) throws Exception {
        String body = mvc.perform(post("/api/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private void createTask(String projectId, String title) throws Exception {
        mvc.perform(post("/api/projects/{id}/tasks", projectId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + title + "\"}"))
                .andExpect(status().isCreated());
    }

    private void deleteProject(String projectId) throws Exception {
        mvc.perform(delete("/api/projects/{id}", projectId).header("X-User", "alice"))
                .andExpect(status().isNoContent());
    }

    // ---- tests ----

    @Test
    void deletedProjectIsHiddenEverywhereAndCanBeRestored() throws Exception {
        String id = createProject(uniqueName());
        createTask(id, "write tests");
        deleteProject(id);

        mvc.perform(get("/api/projects/{id}", id)).andExpect(status().isNotFound());
        mvc.perform(get("/api/projects")).andExpect(jsonPath("$[?(@.id == '" + id + "')]").isEmpty());
        mvc.perform(get("/api/projects/{id}/tasks", id)).andExpect(status().isNotFound());
        mvc.perform(get("/api/trash/projects"))
                .andExpect(jsonPath("$[?(@.id == '" + id + "')].deletedBy").value("alice"));

        mvc.perform(post("/api/trash/projects/{id}/restore", id)).andExpect(status().isOk());

        mvc.perform(get("/api/projects/{id}", id)).andExpect(status().isOk());
        mvc.perform(get("/api/projects/{id}/tasks", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void secondDeleteIsNotFound() throws Exception {
        String id = createProject(uniqueName());
        deleteProject(id);

        mvc.perform(delete("/api/projects/{id}", id).header("X-User", "alice"))
                .andExpect(status().isNotFound());
    }

    @Test
    void deleteNeedsAUserHeader() throws Exception {
        String id = createProject(uniqueName());

        mvc.perform(delete("/api/projects/{id}", id)).andExpect(status().isBadRequest());
        mvc.perform(delete("/api/projects/{id}", id).header("X-User", " ")).andExpect(status().isBadRequest());

        mvc.perform(get("/api/projects/{id}", id)).andExpect(status().isOk());   // nothing was deleted
    }

    @Test
    void duplicateNameIsConflictUntilTheFirstOneIsDeleted() throws Exception {
        String name = uniqueName();
        String firstId = createProject(name);

        mvc.perform(post("/api/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isConflict());

        deleteProject(firstId);
        createProject(name);    // succeeds: the partial index ignores the deleted row
    }

    @Test
    void restoreIsConflictWhenTheNameWasReused() throws Exception {
        String name = uniqueName();
        String oldId = createProject(name);
        deleteProject(oldId);
        createProject(name);

        mvc.perform(post("/api/trash/projects/{id}/restore", oldId)).andExpect(status().isConflict());

        mvc.perform(get("/api/trash/projects"))
                .andExpect(jsonPath("$[?(@.id == '" + oldId + "')]").isNotEmpty());   // still in the trash
    }
}

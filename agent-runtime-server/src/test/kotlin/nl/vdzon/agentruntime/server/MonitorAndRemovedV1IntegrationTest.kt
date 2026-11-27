package nl.vdzon.agentruntime.server

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@SpringBootTest(properties = ["agent-runtime.environment=LOCAL"])
@AutoConfigureMockMvc
class MonitorAndRemovedV1IntegrationTest(@Autowired private val mvc: MockMvc) {
    @Test
    fun `monitor shell is public while management data remains protected`() {
        mvc.perform(get("/")).andExpect(status().isOk)
        mvc.perform(get("/flutter.js")).andExpect(status().isOk)
        mvc.perform(get("/v2/management/workers")).andExpect(status().isUnauthorized)
        mvc.perform(get("/v1/management/environment")).andExpect(status().isUnauthorized)
        mvc.perform(get("/v1/management/environment").header("Authorization", "Bearer local-product-factory-token"))
            .andExpect(status().isForbidden)
        mvc.perform(get("/v1/management/environment").header("Authorization", "Bearer local-admin-token"))
            .andExpect(status().isOk).andExpect(jsonPath("$.environment").value("Acceptatie"))
    }

    @Test
    fun `the v1 job worker and catalog api no longer exists`() {
        val consumer = "Bearer local-product-factory-token"
        mvc.perform(post("/v1/jobs").header("Authorization", consumer).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isNotFound)
        mvc.perform(get("/v1/jobs/11111111-1111-1111-1111-111111111111").header("Authorization", consumer)).andExpect(status().isNotFound)
        mvc.perform(get("/v1/environment-keys?project=HKH").header("Authorization", consumer)).andExpect(status().isNotFound)
        mvc.perform(get("/v1/models").header("Authorization", consumer)).andExpect(status().isNotFound)
        mvc.perform(
            post("/v1/workers/register").header("Authorization", "Bearer local-worker-token").contentType(MediaType.APPLICATION_JSON).content("{}")
        ).andExpect(status().isNotFound)
        mvc.perform(get("/v1/management/workers").header("Authorization", "Bearer local-admin-token")).andExpect(status().isNotFound)
    }
}

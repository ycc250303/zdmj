package com.zdmj.integration.persistence;

import com.jayway.jsonpath.JsonPath;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

@AutoConfigureMockMvc
class LogicalReferenceIntegrityIT extends IntegrationTestBase {

    private final ApiClient api;
    private final MockMvc mockMvc;
    private final TestUsers testUsers;
    private final TestJwt testJwt;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    LogicalReferenceIntegrityIT(DatabaseCleaner databaseCleaner, MockMvc mockMvc,
            TestUsers testUsers, TestJwt testJwt, JdbcTemplate jdbcTemplate) {
        super(databaseCleaner);
        this.api = new ApiClient(mockMvc);
        this.mockMvc = mockMvc;
        this.testUsers = testUsers;
        this.testJwt = testJwt;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Test
    void 写入校验_会话或教育经历不存在_拒绝写入且不留下部分数据() throws Exception {
        TestUsers.Pair pair = testUsers.createPair();
        String tokenA = testJwt.authorize(pair.userA());
        String tokenB = testJwt.authorize(pair.userB());
        String created = ApiClient.requireOk(api.put(tokenB, "/resumes/import/content", """
                {
                  "skills": [{"name": "Java"}],
                  "educations": [{"school": "用户B大学", "major": "计算机", "degree": 3, "startDate": "2020-09-01", "endDate": "2024-06-30"}],
                  "careers": [],
                  "projects": [],
                  "awards": []
                }
                """));
        long foreignEducationId = JsonPath.<Number>read(created, "$.data.educations[0].id").longValue();

        MvcResult missingConversation = mockMvc.perform(MockMvcRequestBuilders.post(ApiClient.PREFIX + "/messages/chat")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"conversationId\":999999999,\"message\":\"你好\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        missingConversation.getAsyncResult(5000);
        ApiClient.assertProblem(mockMvc.perform(asyncDispatch(missingConversation)).andReturn(), 404, 9003);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM messages", Integer.class)).isZero();

        MvcResult foreignEducation = api.put(tokenA, "/resumes/import/content", contentJson(foreignEducationId));
        ApiClient.assertProblem(foreignEducation, 403, 1003);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM skills WHERE user_id = ?", Integer.class, pair.userA().getId())).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM educations WHERE user_id = ?", Integer.class, pair.userA().getId())).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM educations WHERE id = ?", Integer.class, foreignEducationId)).isEqualTo(1);
    }

    @Test
    void 一致性检查_预先构造的孤立记录_能够被发现且合法引用不在结果中() {
        TestUsers.Pair pair = testUsers.createPair();
        jdbcTemplate.update("""
                INSERT INTO jobs (job_name, company_id, company_name, description, location, salary_min, salary_max, salary_type, link)
                VALUES ('孤立岗位', 888888888, '不存在的公司', '描述', '上海', 1, 2, 2, '')
                """);
        jdbcTemplate.update("""
                INSERT INTO knowledge_documents (scope, user_id, type, content)
                VALUES (?, 888888888, 1, 'orphan-doc')
                """, KnowledgeScopeEnum.USER.getCode());
        jdbcTemplate.update("""
                INSERT INTO messages (conversation_id, user_id, role, content, sequence)
                VALUES (888888888, ?, 1, 'orphan-message', 1)
                """, pair.userA().getId());

        jdbcTemplate.update("""
                INSERT INTO knowledge_vectors(document_id,chunk_index,embedding)
                VALUES (999999999,0,?::vector)
                """, "[1," + "0,".repeat(1022) + "0]");

        assertThat(LogicalReferenceChecks.find(jdbcTemplate))
                .extracting(LogicalReferenceChecks.Orphan::sourceTable)
                .containsExactly("messages", "knowledge_documents", "knowledge_vectors", "jobs");
        assertThat(LogicalReferenceChecks.find(jdbcTemplate))
                .filteredOn(orphan -> "jobs".equals(orphan.sourceTable()))
                .hasSize(1);
    }

    private static String contentJson(long educationId) {
        return """
                {
                  "skills": [{"name": "Java"}],
                  "educations": [{"id": %d, "school": "用户B大学", "major": "计算机", "degree": 3, "startDate": "2020-09-01"}],
                  "careers": [],
                  "projects": [],
                  "awards": []
                }
                """.formatted(educationId);
    }
}

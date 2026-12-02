package com.superagent.web.requirement;

import com.superagent.requirement.RequirementService;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RequirementControllerTest {

    @Test
    void bothRoutesUseTheRequestedScope() throws Exception {
        RequirementService service = mock(RequirementService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new RequirementController(service)).build();
        var user = new UsernamePasswordAuthenticationToken("ada", null);

        mvc.perform(get("/api/v1/requirements").principal(user)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/requirements").param("project", "p1").principal(user)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/projects/p2/requirements").param("project", "p1").principal(user)).andExpect(status().isOk());

        verify(service).board(null, "ada");
        verify(service).board("p1", "ada");
        verify(service).board("p2", "ada");
    }
}

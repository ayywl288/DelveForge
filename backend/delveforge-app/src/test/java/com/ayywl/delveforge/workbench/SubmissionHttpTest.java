package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.workbench.ConversationAgent;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SubmissionHttpTest {
    final ConversationAgent agent = mock(ConversationAgent.class);
    final MockMvc mvc = MockMvcBuilders.standaloneSetup(new WorkbenchController(null, agent, null, null, null, 300)).build();
    final String endpoint = "/api/workbench/conversations/chat/messages";

    @Test
    void existingJsonAndAdditionalSelectionBothReceiveCompatibleAcknowledgements() throws Exception {
        when(agent.receive("chat", "q", "T", 4, null))
                .thenReturn(new Workbench.Ack(7, "run", true, "q", "input:7"));
        mvc.perform(post(endpoint).contentType(MediaType.APPLICATION_JSON).content("{\"requestId\":\"q\",\"text\":\"T\",\"requestLimit\":4}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.sequence").value(7)).andExpect(jsonPath("$.runId").value("run"))
                .andExpect(jsonPath("$.newlyStarted").value(true)).andExpect(jsonPath("$.requestId").value("q"))
                .andExpect(jsonPath("$.messageId").value("input:7"));
        when(agent.receive("chat", "q", "T", 4, List.of("user:b")))
                .thenThrow(new WorkbenchRejection(WorkbenchRejection.Kind.BUSY, "同键不同选择"));
        mvc.perform(post(endpoint).contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"q\",\"text\":\"T\",\"requestLimit\":4,\"selectedSkillIds\":[\"user:b\"]}"))
                .andExpect(status().isConflict());
    }
}

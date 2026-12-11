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
        when(agent.receive("chat", "q", "T", 4, null, null))
                .thenReturn(new Workbench.Ack(7, "run", true, "q", "input:7"));
        mvc.perform(post(endpoint).contentType(MediaType.APPLICATION_JSON).content("{\"requestId\":\"q\",\"text\":\"T\",\"requestLimit\":4}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.sequence").value(7)).andExpect(jsonPath("$.runId").value("run"))
                .andExpect(jsonPath("$.newlyStarted").value(true)).andExpect(jsonPath("$.requestId").value("q"))
                .andExpect(jsonPath("$.messageId").value("input:7"));
        when(agent.receive("chat", "q", "T", 4, List.of("user:b"), null))
                .thenThrow(new WorkbenchRejection(WorkbenchRejection.Kind.BUSY, "同键不同选择"));
        mvc.perform(post(endpoint).contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"q\",\"text\":\"T\",\"requestLimit\":4,\"selectedSkillIds\":[\"user:b\"]}"))
                .andExpect(status().isConflict());
    }

    @Test
    void submissionPassesBrowserSessionToTheRunAdmissionBoundary() throws Exception {
        String session = "f2d43583-1f80-47c5-a319-a2bb7c7c68b3";
        when(agent.receive("chat", "new", "T", null, null, session))
                .thenReturn(new Workbench.Ack(8, "run", false, "new", "input:8"));
        mvc.perform(post(endpoint).header(CapabilityController.SESSION_HEADER, session)
                .contentType(MediaType.APPLICATION_JSON).content("{\"requestId\":\"new\",\"text\":\"T\"}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.sequence").value(8));
    }
}

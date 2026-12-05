package com.example.pcaExamAnalyze.web;

import com.example.pcaExamAnalyze.domain.McqSubmission;
import com.example.pcaExamAnalyze.report.*;
import com.example.pcaExamAnalyze.service.*;
import com.example.pcaExamAnalyze.web.dto.ExamStudentDetailsForm;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Controller-level HTTP contracts without a database or live network dependency. */
class StudentAnswerControllerContractTest {
    private McqAnswerWriter writer;
    private McqStudentExamService students;
    private ExamPortalController controller;
    private MockHttpSession session;

    @BeforeEach void setup() {
        writer = mock(McqAnswerWriter.class);
        students = mock(McqStudentExamService.class);
        controller = new ExamPortalController(mock(McqAdminService.class), students,
                mock(McqExamQuestionService.class), writer,
                mock(StudentReportPdfService.class), mock(StudentReportJobs.class),
                mock(StudentPerformanceReportService.class));
        session = new MockHttpSession();
        var details = new ExamStudentDetailsForm();
        details.setRegistrationId("BPF123456");
        details.setNic("200000000001");
        session.setAttribute(ExamDetailsCookie.SESSION_KEY, details);
        when(writer.owns(11L, "BPF123456", "200000000001")).thenReturn(true);
    }

    @Test void autosaveRejectsMissingIdentityAndForeignSubmissions() {
        session.removeAttribute(ExamDetailsCookie.SESSION_KEY);
        assertEquals(HttpStatus.FORBIDDEN, controller.saveAnswer(11L, 1, 1, false, session).getStatusCode());
        var details = new ExamStudentDetailsForm();
        details.setRegistrationId("BPF123456");
        details.setNic("200000000001");
        session.setAttribute(ExamDetailsCookie.SESSION_KEY, details);
        assertEquals(HttpStatus.FORBIDDEN, controller.saveAnswer(15L, 1, 1, false, session).getStatusCode());
        verify(writer, never()).save(anyLong(), anyInt(), anyInt());
    }

    @Test void autosaveUsesOwnershipCacheAndReturnsDefinitiveUnprocessableStatusForClosedPapers() {
        when(writer.save(11L, 1, 1)).thenReturn(true);
        assertEquals(HttpStatus.OK, controller.saveAnswer(11L, 1, 1, false, session).getStatusCode());
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, controller.saveAnswer(11L, 1, null, false, session).getStatusCode());
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, controller.saveAnswer(11L, 2, 2, false, session).getStatusCode());
        verify(writer, times(1)).owns(11L, "BPF123456", "200000000001");
        verify(writer).save(11L, 1, 1);
    }

    @Test void clearingAnswersReportsSuccessAndRefusal() {
        when(writer.clear(11L, 2)).thenReturn(true);
        assertEquals(HttpStatus.OK, controller.saveAnswer(11L, 2, null, true, session).getStatusCode());
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, controller.saveAnswer(11L, 3, null, true, session).getStatusCode());
        verify(writer).clear(11L, 2);
        verify(writer).clear(11L, 3);
    }

    @Test void questionTimePayloadFiltersInvalidKeysAndValues() {
        assertEquals(HttpStatus.FORBIDDEN, controller.saveTimes(14L, Map.of("t1","10"), session).getStatusCode());
        var values = Map.of("t1","12", "t50","41", "t1000","99",
                "t5","non-numeric", "not-a-time","30", "t2","9999999");
        assertEquals(HttpStatus.OK, controller.saveTimes(11L, values, session).getStatusCode());
        verify(writer).saveTimes(eq(11L), eq(Map.of(1, 12, 50, 41)));
    }

    @Test void bulkAnswerPayloadSeparatesQuestionSelectionsFromTimers() {
        var status = new McqStudentExamService.SaveStatus(2, 50, 120);
        when(students.saveAnswers(eq(11L), anyMap(), anyMap(), any())).thenReturn(status);
        var response = controller.saveAnswers(11L, Map.of("q1","2","q2","4","t1","20","csrf","ignored"), session);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertSame(status, response.getBody());
        verify(students).saveAnswers(eq(11L), eq(Map.of(1,2,2,4)), eq(Map.of(1,20)), any());
    }

    @Test void bulkAnswerValidationAndOptimisticConflictHaveStableResponseCodes() {
        assertEquals(HttpStatus.BAD_REQUEST, controller.saveAnswers(11L, Map.of("q1","bad"), session).getStatusCode());
        when(students.saveAnswers(eq(11L), anyMap(), anyMap(), any()))
                .thenThrow(new ObjectOptimisticLockingFailureException(McqSubmission.class, 11L));
        assertEquals(HttpStatus.CONFLICT, controller.saveAnswers(11L, Map.of("q1","1"), session).getStatusCode());
    }

    @Test void duplicateSnapshotQuestionIsRejectedWithoutCallingTheService() {
        var snapshot = new LinkedMultiValueMap<String, String>();
        snapshot.add("snapshot", "1");
        snapshot.add("q1", "1");
        snapshot.add("q1", "2");
        assertEquals(422, controller.finishExam(11L, snapshot, session).getStatusCode().value());
        verifyNoInteractions(students);
    }

    @Test void finalSubmitReturnsConflictAndBadRequestWithoutClaimingSuccess() {
        var snapshot = new LinkedMultiValueMap<String, String>();
        snapshot.add("snapshot", "1");
        snapshot.add("q1", "1");
        when(students.finish(eq(11L), any(), anyMap(), anyMap(), anyInt()))
                .thenThrow(new ObjectOptimisticLockingFailureException(McqSubmission.class, 11L))
                .thenThrow(new IllegalArgumentException("Invalid final snapshot"));
        assertEquals(HttpStatus.CONFLICT, controller.finishExam(11L, snapshot, session).getStatusCode());
        assertEquals(422, controller.finishExam(11L, snapshot, session).getStatusCode().value());
    }

    @Test void legacyFormDoesNotAcknowledgeMissingSnapshot() {
        var incomplete = new LinkedMultiValueMap<String, String>();
        incomplete.add("q1", "1");
        var redirect = controller.submitExam(11L, incomplete, session, new RedirectAttributesModelMap());
        assertEquals("redirect:/exam/session/11", redirect);
        verifyNoInteractions(students);
    }

    @Test void clearDetailsInvalidatesSavedIdentityAndBrowserCookie() {
        var request = new MockHttpServletRequest("POST", "/exam/details/clear");
        var response = new MockHttpServletResponse();
        assertEquals("redirect:/exam", controller.clearStudentDetails(session, request, response));
        assertNull(session.getAttribute(ExamDetailsCookie.SESSION_KEY));
        assertEquals(0, response.getCookies()[0].getMaxAge());
    }
}

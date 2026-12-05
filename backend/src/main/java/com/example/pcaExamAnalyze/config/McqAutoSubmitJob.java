package com.example.pcaExamAnalyze.config;

import com.example.pcaExamAnalyze.service.McqStudentExamService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Preserves expired timed papers for review when no final snapshot was confirmed. */
@Component
@EnableScheduling
public class McqAutoSubmitJob {

    private static final Logger log = LoggerFactory.getLogger(McqAutoSubmitJob.class);

    private final McqStudentExamService studentExams;

    public McqAutoSubmitJob(McqStudentExamService studentExams) {
        this.studentExams = studentExams;
    }

    @Scheduled(initialDelay = 30_000, fixedDelay = 30_000)
    public void submitOverduePapers() {
        try {
            int count = 0;
            for (Long submissionId : studentExams.overdueSubmissionIds(100)) {
                try {
                    if (studentExams.autoSubmitOverdueById(submissionId)) count++;
                } catch (RuntimeException ex) {
                    // A conflict or corrupt single submission must not block other students.
                    log.warn("Could not flag overdue MCQ paper {} for review: {}", submissionId, ex.getMessage());
                }
            }
            if (count > 0) log.info("Flagged {} overdue MCQ paper(s) for review", count);
        } catch (RuntimeException ex) {
            log.warn("MCQ deadline review sweep failed: {}", ex.getMessage());
        }
    }
}

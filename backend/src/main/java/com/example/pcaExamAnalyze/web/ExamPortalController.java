package com.example.pcaExamAnalyze.web;

import com.example.pcaExamAnalyze.service.McqAdminService;
import com.example.pcaExamAnalyze.service.McqStudentExamService;
import com.example.pcaExamAnalyze.web.dto.ExamStudentDetailsForm;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.stereotype.Controller;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.beans.propertyeditors.StringTrimmerEditor;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.InitBinder;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.util.MultiValueMap;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;

/** Public entry point for the passwordless PCA MCQ Exam System. */
@Controller
public class ExamPortalController {

    private final com.example.pcaExamAnalyze.report.StudentReportPdfService studentReports;
    private final com.example.pcaExamAnalyze.report.StudentReportJobs studentReportJobs;
    private final com.example.pcaExamAnalyze.report.StudentPerformanceReportService performanceReports;
    private final McqAdminService mcqAdminService;
    private final McqStudentExamService studentExamService;
    private final com.example.pcaExamAnalyze.service.McqExamQuestionService questionImages;
    private final com.example.pcaExamAnalyze.service.McqAnswerWriter answerWriter;

    public ExamPortalController(McqAdminService mcqAdminService, McqStudentExamService studentExamService,
                                com.example.pcaExamAnalyze.service.McqExamQuestionService questionImages,
                                com.example.pcaExamAnalyze.service.McqAnswerWriter answerWriter, com.example.pcaExamAnalyze.report.StudentReportPdfService studentReports,
                                com.example.pcaExamAnalyze.report.StudentReportJobs studentReportJobs,
                                com.example.pcaExamAnalyze.report.StudentPerformanceReportService performanceReports) {
        this.performanceReports = performanceReports;
        this.studentReportJobs = studentReportJobs;
        this.studentReports = studentReports;
        this.questionImages = questionImages;
        this.answerWriter = answerWriter;
        this.mcqAdminService = mcqAdminService;
        this.studentExamService = studentExamService;
    }

    private static final String STUDENT_DETAILS_SESSION_KEY = ExamDetailsCookie.SESSION_KEY;
    private static final String RESULT_LOOKUP_SESSION_KEY = "mcqResultLookup";
    /** Submission ids this browser session already proved ownership of (saves one DB query per answer). */
    private static final String OWNED_SUBMISSIONS_SESSION_KEY = "mcqOwnedSubmissions";

    private static final List<String> STREAMS = List.of(
            "Bio Science", "Physical Science");

    private static final List<String> DISTRICTS = List.of(
            "Colombo", "Gampaha", "Kalutara", "Kandy", "Matale", "Nuwara Eliya",
            "Galle", "Matara", "Hambantota", "Jaffna", "Kilinochchi", "Mannar",
            "Vavuniya", "Mullaitivu", "Batticaloa", "Ampara", "Trincomalee",
            "Kurunegala", "Puttalam", "Anuradhapura", "Polonnaruwa", "Badulla",
            "Monaragala", "Ratnapura", "Kegalle");

    /** Trim pasted/autofilled text before Bean Validation checks the form fields. */
    @InitBinder("studentDetails")
    void trimStudentDetails(WebDataBinder binder) {
        binder.registerCustomEditor(String.class, new StringTrimmerEditor(false));
    }

    @GetMapping({"/exam", "/exam/"})
    public String examPortal(@RequestParam(defaultValue = "0") int page,
                             @RequestParam(defaultValue = "") String q,
                             @RequestParam(defaultValue = "") String batch,
                             @RequestParam(defaultValue = "") String month,
                             @RequestParam(required = false) Integer year,
                             @RequestHeader(value = "X-Requested-With", required = false) String requestedWith,
                             Model model, HttpSession session) {
        if ("XMLHttpRequest".equals(requestedWith)) {
            addExamResultsModel(model, page, q, batch, month, year);
            return "exam/index :: examResults";
        }
        addExamPortalModel(model, session, page, q, batch, month, year);
        return "exam/index";
    }

    /** Server clock for the start-time countdown, so a wrong device clock cannot skew it. */
    @GetMapping("/exam/time")
    public ResponseEntity<Map<String, Long>> serverTime() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("now", System.currentTimeMillis()));
    }

    @GetMapping("/exam/p/{slug}")
    public String sharedExam(@PathVariable String slug, Model model, HttpSession session) {
        var exam = studentExamService.examDetails(slug);
        ExamStudentDetailsForm details = savedDetails(session);
        model.addAttribute("exam", exam);
        model.addAttribute("serverNowMillis", System.currentTimeMillis());
        model.addAttribute("studentDetails", details);
        model.addAttribute("hasSavedStudentDetails", details != null);
        model.addAttribute("savedStudentName", details == null ? null : details.getFullName());
        model.addAttribute("alreadySubmitted", studentExamService.alreadySubmitted(exam.id(), details));
        return "exam/details";
    }

    @GetMapping("/exam/details")
    public String studentDetails(@RequestParam(defaultValue = "") String returnTo,
                                 Model model, HttpSession session) {
        if (!model.containsAttribute("studentDetails")) {
            ExamStudentDetailsForm saved = savedDetails(session);
            model.addAttribute("studentDetails", saved == null ? new ExamStudentDetailsForm() : saved);
        }
        addExamPortalModel(model, session);
        model.addAttribute("detailsModal", true);
        model.addAttribute("detailsReturnTo", safeReturnTo(returnTo));
        return "exam/index";
    }

    @GetMapping("/exam/admin-login")
    public String adminLogin(Model model, HttpSession session, Authentication authentication) {
        if (authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> authority.getAuthority().equals("ROLE_TEACHER"))) {
            return "redirect:/exam/admin";
        }
        addExamPortalModel(model, session);
        model.addAttribute("adminLoginModal", true);
        return "exam/index";
    }

    @GetMapping("/exam/result")
    public String myResult(Model model, HttpSession session) {
        addExamPortalModel(model, session);
        ExamStudentDetailsForm details = savedDetails(session);
        ResultLookup lookup = savedResultLookup(session);
        model.addAttribute("resultRegistrationId", details != null ? details.getRegistrationId()
                : lookup == null ? "" : lookup.registrationId());
        model.addAttribute("resultNic", details != null ? details.getNic() : lookup == null ? "" : lookup.nic());
        model.addAttribute("resultModal", true);
        return "exam/index";
    }

    @PostMapping("/exam/result")
    public String openMyResults(@RequestParam String registrationId,
                                @RequestParam String nic,
                                Model model, HttpSession session) {
        String normalizedRegistration = registrationId == null ? ""
                : registrationId.trim().toUpperCase(Locale.ROOT);
        String normalizedNic = nic == null ? "" : nic.replaceAll("\\D", "");
        if (normalizedRegistration.isBlank() || normalizedRegistration.length() > 40
                || !normalizedNic.matches("[0-9]{12}")) {
            addExamPortalModel(model, session);
            model.addAttribute("resultModal", true);
            model.addAttribute("resultLookupError", "Enter a valid Registration ID and 12 digit NIC number");
            model.addAttribute("resultRegistrationId", normalizedRegistration);
            model.addAttribute("resultNic", normalizedNic);
            return "exam/index";
        }
        session.setAttribute(RESULT_LOOKUP_SESSION_KEY, new ResultLookup(normalizedRegistration, normalizedNic));
        return "redirect:/exam/results";
    }

    @GetMapping("/exam/results")
    public String myResultsDashboard(Model model, HttpSession session) {
        ResultLookup lookup = savedResultLookup(session);
        if (lookup == null) return "redirect:/exam/result";
        model.addAttribute("dashboard", studentExamService.resultsDashboard(lookup.registrationId(), lookup.nic()));
        return "exam/results";
    }

    @GetMapping("/exam/results/{submissionId}")
    public String myResultDetail(@PathVariable Long submissionId, Model model, HttpSession session,
                                 RedirectAttributes redirect) {
        ResultLookup lookup = savedResultLookup(session);
        if (lookup == null) return "redirect:/exam/result";
        try {
            model.addAttribute("result", studentExamService.resultBySubmission(
                    submissionId, lookup.registrationId(), lookup.nic()));
            return "exam/result-detail";
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addFlashAttribute("examError", ex.getMessage());
            return "redirect:/exam/results";
        }
    }

    @PostMapping("/exam/results/{submissionId}/report/start")
    public ResponseEntity<?> startStudentReport(@PathVariable Long submissionId, HttpSession session) {
        try {
            ResultLookup identity = requireReportAccess(submissionId, session);
            String job = studentReportJobs.start(session.getId(), submissionId, identity.registrationId(), identity.nic());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("job", job));
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return ResponseEntity.status(403).cacheControl(CacheControl.noStore())
                    .body(Map.of("message", "The report requires your own released result. Please open My Results again."));
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
                    .body(Map.of("message", "Reports are busy. Please try again shortly."));
        }
    }

    @GetMapping("/exam/results/{submissionId}/report/{jobId}/status")
    public ResponseEntity<?> studentReportStatus(@PathVariable Long submissionId, @PathVariable String jobId,
                                                HttpSession session) {
        try {
            requireReportAccess(submissionId, session);
            var job = studentReportJobs.get(jobId, session.getId());
            if (job == null || !job.submissionId.equals(submissionId))
                return ResponseEntity.status(404).cacheControl(CacheControl.noStore()).build();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(job.status());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build();
        }
    }

    @GetMapping("/exam/results/{submissionId}/report/{jobId}/file")
    public ResponseEntity<byte[]> studentReportFile(@PathVariable Long submissionId, @PathVariable String jobId,
                                                   HttpSession session) {
        try {
            requireReportAccess(submissionId, session);
            var job = studentReportJobs.get(jobId, session.getId());
            if (job == null || !job.submissionId.equals(submissionId))
                return ResponseEntity.status(404).cacheControl(CacheControl.noStore()).build();
            var pdf = job.pdf();
            if (pdf == null) return ResponseEntity.status(409).cacheControl(CacheControl.noStore()).build();
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).cacheControl(CacheControl.noStore())
                    .contentLength(pdf.bytes().length)
                    .header("Content-Disposition", org.springframework.http.ContentDisposition.attachment()
                            .filename(pdf.fileName()).build().toString()).body(pdf.bytes());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build();
        }
    }

    /** Cross-exam subject analysis for the released results the student ticked on My Results. */
    @PostMapping("/exam/results/analysis/start")
    public ResponseEntity<?> startPerformanceReport(@RequestParam(name = "ids", required = false) List<Long> ids,
                                                    HttpSession session) {
        ResultLookup identity = savedResultLookup(session);
        if (identity == null) return ResponseEntity.status(403).cacheControl(CacheControl.noStore())
                .body(Map.of("message", "Please open My Results again to verify your details."));
        try {
            performanceReports.verify(ids, identity.registrationId(), identity.nic());
            String job = studentReportJobs.startAnalysis(session.getId(), ids, identity.registrationId(), identity.nic());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("job", job));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("message", ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).body(Map.of("message", ex.getMessage()));
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
                    .body(Map.of("message", "Reports are busy. Please try again shortly."));
        }
    }

    @GetMapping("/exam/results/analysis/{jobId}/status")
    public ResponseEntity<?> performanceReportStatus(@PathVariable String jobId, HttpSession session) {
        var job = performanceJob(jobId, session);
        if (job == null) return ResponseEntity.status(404).cacheControl(CacheControl.noStore()).build();
        ResultLookup identity = savedResultLookup(session);
        try {
            performanceReports.verify(job.submissionIds, identity.registrationId(), identity.nic());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(job.status());
    }

    @GetMapping("/exam/results/analysis/{jobId}/file")
    public ResponseEntity<byte[]> performanceReportFile(@PathVariable String jobId, HttpSession session) {
        var job = performanceJob(jobId, session);
        if (job == null) return ResponseEntity.status(404).cacheControl(CacheControl.noStore()).build();
        ResultLookup identity = savedResultLookup(session);
        try {
            performanceReports.verify(job.submissionIds, identity.registrationId(), identity.nic());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build();
        }
        var pdf = job.pdf();
        if (pdf == null) return ResponseEntity.status(409).cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).cacheControl(CacheControl.noStore())
                .contentLength(pdf.bytes().length)
                .header("Content-Disposition", org.springframework.http.ContentDisposition.attachment()
                        .filename(pdf.fileName()).build().toString()).body(pdf.bytes());
    }

    private com.example.pcaExamAnalyze.report.StudentReportJobs.Job performanceJob(String jobId, HttpSession session) {
        if (savedResultLookup(session) == null) return null;
        var job = studentReportJobs.get(jobId, session.getId());
        return job == null || job.submissionId != -1L ? null : job;
    }

    private ResultLookup requireReportAccess(Long submissionId, HttpSession session) {
        ResultLookup identity = savedResultLookup(session);
        var details = savedDetails(session);
        if (identity == null && details != null) identity = new ResultLookup(details.getRegistrationId(), details.getNic());
        if (identity == null) throw new IllegalStateException("Student details are required");
        if (!studentExamService.resultBySubmission(submissionId, identity.registrationId(), identity.nic()).released())
            throw new IllegalStateException("Results are not released");
        return identity;
    }
    @GetMapping("/exam/results/{submissionId}/report.pdf")
    public ResponseEntity<byte[]> studentReport(@PathVariable Long submissionId, HttpSession session) {
        var lookup = savedResultLookup(session);
        var details = savedDetails(session);
        if (lookup == null && details == null) return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build();
        try {
            var pdf = studentReports.render(submissionId,
                    lookup != null ? lookup.registrationId() : details.getRegistrationId(),
                    lookup != null ? lookup.nic() : details.getNic());
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).cacheControl(CacheControl.noStore())
                    .header("Content-Disposition", org.springframework.http.ContentDisposition.attachment()
                            .filename(pdf.fileName()).build().toString()).body(pdf.bytes());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build();
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            return McqAdminController.reportsBusy();
        }
    }
    @PostMapping("/exam/details")
    public String saveStudentDetails(
            @Valid @ModelAttribute("studentDetails") ExamStudentDetailsForm form,
            BindingResult binding,
            @RequestParam(defaultValue = "") String returnTo,
            Model model,
            HttpSession session,
            HttpServletRequest request,
            HttpServletResponse response) {
        form.normalize();
        validateManagedChoice("batch", form.getBatch(), mcqAdminService.activeBatchNames(), binding);
        validateManagedChoice("stream", form.getStream(), STREAMS, binding);
        validateManagedChoice("district", form.getDistrict(), DISTRICTS, binding);
        if (binding.hasErrors()) {
            addExamPortalModel(model, session);
            model.addAttribute("detailsModal", true);
            model.addAttribute("detailsReturnTo", safeReturnTo(returnTo));
            return "exam/index";
        }
        session.setAttribute(STUDENT_DETAILS_SESSION_KEY, form);
        session.removeAttribute(OWNED_SUBMISSIONS_SESSION_KEY);
        ExamDetailsCookie.write(request, response, form);
        return "redirect:" + safeReturnTo(returnTo);
    }

    @PostMapping("/exam/p/{slug}/start")
    public String startExam(@PathVariable String slug, HttpSession session, RedirectAttributes redirect) {
        ExamStudentDetailsForm details = savedDetails(session);
        if (details == null) return "redirect:/exam/details?returnTo=/exam/p/" + slug;
        try {
            var submission = studentExamService.startOrResume(slug, details);
            if (submission.getStatus() == com.example.pcaExamAnalyze.domain.McqSubmissionStatus.SUBMITTED
                    || submission.isNeedsReview()) {
                return "redirect:/exam/p/" + slug + "/result";
            }
            return "redirect:/exam/session/" + submission.getId();
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addFlashAttribute("examError", ex.getMessage());
            return "redirect:/exam/p/" + slug;
        }
    }

    @GetMapping("/exam/session/{submissionId}")
    public String examWorkspace(@PathVariable Long submissionId, Model model, HttpSession session,
                                RedirectAttributes redirect) {
        try {
            var workspace = studentExamService.workspace(submissionId, savedDetails(session));
            if ("SUBMITTED".equals(workspace.status()) || "NEEDS_REVIEW".equals(workspace.status())) {
                return "redirect:/exam/p/" + workspace.slug() + "/result";
            }
            rememberOwnership(session, submissionId);
            model.addAttribute("workspace", workspace);
            model.addAttribute("questionNumbers", IntStream.rangeClosed(1, workspace.totalQuestions()).boxed().toList());
            model.addAttribute("optionNumbers", IntStream.rangeClosed(1, workspace.optionsPerQuestion()).boxed().toList());
            return workspace.questionImages() ? "exam/session-step" : "exam/session";
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addFlashAttribute("examError", ex.getMessage());
            return "redirect:/exam";
        }
    }

    @GetMapping("/exam/session/{submissionId}/questions/{question}/image")
    public ResponseEntity<byte[]> questionImage(@PathVariable Long submissionId, @PathVariable int question,
                                                HttpSession session) {
        try {
            return studentExamService.questionImage(submissionId, question, savedDetails(session))
                    .map(image -> QuestionImageResponses.of(image, questionImages.imageRedirectUrl(image)))
                    .orElseGet(() -> ResponseEntity.notFound().build());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return ResponseEntity.notFound().build();
        }
    }

    /** Question images for the result review page (student who submitted the paper only). */
    @GetMapping("/exam/results/{submissionId}/questions/{question}/image")
    public ResponseEntity<byte[]> resultQuestionImage(@PathVariable Long submissionId, @PathVariable int question,
                                                      HttpSession session) {
        ExamStudentDetailsForm details = savedDetails(session);
        ResultLookup lookup = savedResultLookup(session);
        var image = details != null
                ? studentExamService.resultQuestionImage(submissionId, question, details.getRegistrationId(), details.getNic())
                : java.util.Optional.<com.example.pcaExamAnalyze.domain.McqExamQuestion>empty();
        if (image.isEmpty() && lookup != null) {
            image = studentExamService.resultQuestionImage(submissionId, question, lookup.registrationId(), lookup.nic());
        }
        return image.map(img -> QuestionImageResponses.of(img, questionImages.imageRedirectUrl(img)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    // Supporting images use the same ownership checks as the main question image.
    @GetMapping("/exam/session/{submissionId}/questions/{question}/sub-images/{imageId}")
    public ResponseEntity<byte[]> sessionSubImage(@PathVariable Long submissionId, @PathVariable int question,
                                                  @PathVariable Long imageId, HttpSession session) {
        try {
            var parent = studentExamService.questionImage(submissionId, question, savedDetails(session));
            return parent.flatMap(p -> questionImages.subImage(p.getExam().getId(), question, imageId))
                    .map(img -> QuestionImageResponses.of(img, questionImages.subImageRedirectUrl(img)))
                    .orElseGet(() -> ResponseEntity.notFound().build());
        } catch (IllegalArgumentException | IllegalStateException ex) { return ResponseEntity.notFound().build(); }
    }

    @GetMapping("/exam/results/{submissionId}/questions/{question}/sub-images/{imageId}")
    public ResponseEntity<byte[]> resultSubImage(@PathVariable Long submissionId, @PathVariable int question,
                                                 @PathVariable Long imageId, HttpSession session) {
        var details = savedDetails(session);
        var lookup = savedResultLookup(session);
        var parent = details == null ? java.util.Optional.<com.example.pcaExamAnalyze.domain.McqExamQuestion>empty()
                : studentExamService.resultQuestionImage(submissionId, question, details.getRegistrationId(), details.getNic());
        if (parent.isEmpty() && lookup != null)
            parent = studentExamService.resultQuestionImage(submissionId, question, lookup.registrationId(), lookup.nic());
        return parent.flatMap(p -> questionImages.subImage(p.getExam().getId(), question, imageId))
                .map(img -> QuestionImageResponses.of(img, questionImages.subImageRedirectUrl(img)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** Autosave of one answer: a single SQL upsert, safe to retry (idempotent). */
    @PostMapping("/exam/session/{submissionId}/answer")
    public ResponseEntity<?> saveAnswer(@PathVariable Long submissionId,
                                        @RequestParam int question,
                                        @RequestParam(required = false) Integer option,
                                        @RequestParam(defaultValue = "false") boolean clear,
                                        HttpSession session) {
        ExamStudentDetailsForm details = savedDetails(session);
        if (details == null) {
            return ResponseEntity.status(403).body(Map.of("message", "Your saved student details are required"));
        }
        if (!ownsSubmission(session, submissionId, details)) {
            return ResponseEntity.status(403).body(Map.of("message", "This exam session does not belong to the saved student details"));
        }
        if (clear) {
            if (answerWriter.clear(submissionId, question)) {
                return ResponseEntity.ok(Map.of("saved", true));
            }
            return ResponseEntity.unprocessableEntity().body(Map.of("saved", false,
                    "message", "This answer could not be cleared - the paper may be submitted or the time has ended"));
        }
        if (option == null || !answerWriter.save(submissionId, question, option)) {
            // 422 = definitive: the paper is submitted, time is over, or the choice is invalid. Do not retry.
            return ResponseEntity.unprocessableEntity().body(Map.of("saved", false,
                    "message", "This answer could not be saved - the paper may be submitted or the time has ended"));
        }
        return ResponseEntity.ok(Map.of("saved", true));
    }

    /** Time spent per question (t1=12&t2=40...): one cheap batched upsert, best effort. */
    @PostMapping("/exam/session/{submissionId}/times")
    public ResponseEntity<?> saveTimes(@PathVariable Long submissionId,
                                       @RequestParam Map<String, String> parameters,
                                       HttpSession session) {
        ExamStudentDetailsForm details = savedDetails(session);
        if (details == null || !ownsSubmission(session, submissionId, details)) {
            return ResponseEntity.status(403).body(Map.of("message", "This exam session does not belong to the saved student details"));
        }
        Map<Integer, Integer> times = new java.util.LinkedHashMap<>();
        parameters.forEach((key, value) -> {
            if (key.matches("t\\d{1,3}") && value.matches("\\d{1,6}")) times.put(Integer.parseInt(key.substring(1)), Integer.parseInt(value));
        });
        answerWriter.saveTimes(submissionId, times);
        return ResponseEntity.ok(Map.of("saved", true));
    }

    @PostMapping("/exam/session/{submissionId}/answers")
    public ResponseEntity<?> saveAnswers(@PathVariable Long submissionId,
                                         @RequestParam Map<String, String> parameters,
                                         HttpSession session) {
        try {
            Map<Integer, Integer> answers = new java.util.LinkedHashMap<>();
            Map<Integer, Integer> questionTimes = new java.util.LinkedHashMap<>();
            parameters.forEach((key, value) -> {
                if (key.matches("q\\d+")) {
                    answers.put(Integer.parseInt(key.substring(1)), Integer.parseInt(value));
                } else if (key.matches("t\\d+") && value.matches("\\d{1,6}")) {
                    questionTimes.put(Integer.parseInt(key.substring(1)), Integer.parseInt(value));
                }
            });
            return ResponseEntity.ok(studentExamService.saveAnswers(
                    submissionId, answers, questionTimes, savedDetails(session)));
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        } catch (ObjectOptimisticLockingFailureException conflict) {
            // Another save or the submit touched this paper at the same moment; the page retries.
            return ResponseEntity.status(409).body(Map.of("message", "Answers are being saved. Please wait."));
        }
    }

    @GetMapping("/exam/session/{submissionId}/csrf")
    public ResponseEntity<?> refreshSubmissionToken(@PathVariable Long submissionId, HttpSession session,
                                                     HttpServletRequest request) {
        var details = savedDetails(session);
        if (details == null || !ownsSubmission(session, submissionId, details)) {
            return ResponseEntity.status(403).cacheControl(CacheControl.noStore())
                    .body(Map.of("status", "SESSION_REQUIRED", "message", "Reopen the exam with your saved details."));
        }
        var csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        if (csrf == null) return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("parameterName", csrf.getParameterName(), "token", csrf.getToken()));
    }

    @PostMapping("/exam/session/{submissionId}/finish")
    public ResponseEntity<?> finishExam(@PathVariable Long submissionId,
                                        @RequestParam MultiValueMap<String, String> fields,
                                        HttpSession session) {
        try {
            var result = finishSnapshot(submissionId, fields, session);
            if (result.status() != McqStudentExamService.FinishStatus.SUBMITTED) {
                return ResponseEntity.status(409).cacheControl(CacheControl.noStore())
                        .body(Map.of("status", result.status().name(), "saved", result.savedAnswers(),
                                "message", finishMessage(result.status())));
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(Map.of("status", "SUBMITTED", "saved", result.savedAnswers(), "answers", result.answers(),
                            "redirect", "/exam/p/" + result.slug() + "/result"));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.unprocessableEntity().cacheControl(CacheControl.noStore())
                    .body(Map.of("status", "INVALID_SNAPSHOT", "message", ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(403).cacheControl(CacheControl.noStore())
                    .body(Map.of("status", "SESSION_REQUIRED", "message", ex.getMessage()));
        } catch (ObjectOptimisticLockingFailureException | org.springframework.dao.DataIntegrityViolationException conflict) {
            return ResponseEntity.status(409).cacheControl(CacheControl.noStore())
                    .body(Map.of("status", "RETRY", "message", "Could not verify your answers yet. Please retry."));
        }
    }

    @PostMapping("/exam/session/{submissionId}/submit")
    public String submitExam(@PathVariable Long submissionId, @RequestParam MultiValueMap<String, String> fields,
                             HttpSession session, RedirectAttributes redirect) {
        try {
            var result = finishSnapshot(submissionId, fields, session);
            if (result.status() == McqStudentExamService.FinishStatus.SUBMITTED) {
                return "redirect:/exam/p/" + result.slug() + "/result";
            }
            redirect.addFlashAttribute("examError", finishMessage(result.status()));
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addFlashAttribute("examError", ex.getMessage());
        } catch (ObjectOptimisticLockingFailureException | org.springframework.dao.DataIntegrityViolationException conflict) {
            redirect.addFlashAttribute("examError", "Could not verify your answers yet. Please retry.");
        }
        return "redirect:/exam/session/" + submissionId;
    }

    private McqStudentExamService.SubmitResult finishSnapshot(Long submissionId, MultiValueMap<String, String> fields,
                                                              HttpSession session) {
        if (!List.of("1").equals(fields.get("snapshot"))) {
            throw new IllegalArgumentException("Reload the exam to submit a complete answer snapshot.");
        }
        Map<Integer, Integer> answers = new LinkedHashMap<>();
        Map<Integer, Integer> times = new LinkedHashMap<>();
        fields.forEach((name, values) -> {
            if (name.startsWith("q")) {
                if (!name.matches("q[1-9]\\d{0,2}") || values.size() != 1
                        || !values.getFirst().matches("\\d{0,2}")) {
                    throw new IllegalArgumentException("Invalid or repeated answer in the final snapshot.");
                }
                var value = values.getFirst();
                answers.put(Integer.parseInt(name.substring(1)), value.isEmpty() ? null : Integer.valueOf(value));
            } else if (name.matches("t[1-9]\\d{0,2}") && values.size() == 1 && values.getFirst().matches("\\d{1,6}")) {
                times.put(Integer.parseInt(name.substring(1)), Integer.valueOf(values.getFirst()));
            }
        });
        return studentExamService.finish(submissionId, savedDetails(session), answers, times, -1);
    }

    private static String finishMessage(McqStudentExamService.FinishStatus status) {
        return switch (status) {
            case NEEDS_REVIEW -> "The final answers could not be confirmed. Keep this browser open and contact the teacher.";
            case CONFLICT -> "This paper already has a different confirmed submission. Your local answers were kept.";
            case CLOSED -> "The examination is closed. Your final answers were not confirmed.";
            case SUBMITTED -> throw new IllegalArgumentException("A verified result does not have an error message.");
        };
    }

    @GetMapping("/exam/p/{slug}/result")
    public String examResult(@PathVariable String slug, Model model, HttpSession session,
                             RedirectAttributes redirect) {
        try {
            model.addAttribute("result", studentExamService.result(slug, savedDetails(session)));
            return "exam/result";
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addFlashAttribute("examError", ex.getMessage());
            return "redirect:/exam/p/" + slug;
        }
    }

    @GetMapping("/exam/p/{slug}/result-lookup")
    public String resultLookup(@PathVariable String slug, Model model) {
        model.addAttribute("exam", studentExamService.examDetails(slug));
        return "exam/result-lookup";
    }

    @PostMapping("/exam/p/{slug}/result-lookup")
    public String findResult(@PathVariable String slug,
                             @RequestParam String registrationId,
                             @RequestParam String nic,
                             Model model, HttpSession session) {
        try {
            var result = studentExamService.result(slug, registrationId, nic);
            // Remember the verified lookup so the review's question images can be loaded.
            session.setAttribute(RESULT_LOOKUP_SESSION_KEY, new ResultLookup(result.registrationId(), result.nic()));
            model.addAttribute("result", result);
            return "exam/result";
        } catch (IllegalArgumentException | IllegalStateException ex) {
            model.addAttribute("exam", studentExamService.examDetails(slug));
            model.addAttribute("lookupError", ex.getMessage());
            model.addAttribute("registrationId", registrationId == null ? "" : registrationId.trim());
            return "exam/result-lookup";
        }
    }

    @PostMapping("/exam/details/clear")
    public String clearStudentDetails(HttpSession session, HttpServletRequest request, HttpServletResponse response) {
        session.removeAttribute(STUDENT_DETAILS_SESSION_KEY);
        session.removeAttribute(OWNED_SUBMISSIONS_SESSION_KEY);
        ExamDetailsCookie.clear(request, response);
        session.removeAttribute(RESULT_LOOKUP_SESSION_KEY);
        return "redirect:/exam";
    }

    private void addExamPortalModel(Model model, HttpSession session) {
        addExamPortalModel(model, session, 0, "", "", "", null);
    }

    private void addExamPortalModel(Model model, HttpSession session, int page, String search,
                                    String batch, String month, Integer year) {
        addExamResultsModel(model, page, search, batch, month, year);
        model.addAttribute("examFilterYears", mcqAdminService.publicExamYears());
        model.addAttribute("examFilterMonths", McqAdminService.MONTHS);
        ExamStudentDetailsForm details = savedDetails(session);
        model.addAttribute("hasSavedStudentDetails", details != null);
        model.addAttribute("savedStudentName", details == null ? null : details.getFullName());
        addDetailsOptions(model);
    }

    private void addExamResultsModel(Model model, int page, String search,
                                     String batch, String month, Integer year) {
        var examPage = mcqAdminService.publicExamPage(page, search, batch, month, year);
        model.addAttribute("examPage", examPage);
        model.addAttribute("exams", examPage.items());
        model.addAttribute("examSearch", search);
        model.addAttribute("selectedExamBatch", batch);
        model.addAttribute("selectedExamMonth", month);
        model.addAttribute("selectedExamYear", year);
    }

    private void addDetailsOptions(Model model) {
        model.addAttribute("examBatches", mcqAdminService.activeBatchNames());
        model.addAttribute("examStreams", STREAMS);
        model.addAttribute("examDistricts", DISTRICTS);
    }

    private static void validateManagedChoice(
            String field, String value, List<String> allowed, BindingResult binding) {
        if (value != null && !value.isBlank() && !allowed.contains(value)) {
            binding.rejectValue(field, "invalid", "Select a valid option");
        }
    }

    @SuppressWarnings("unchecked")
    private boolean ownsSubmission(HttpSession session, Long submissionId, ExamStudentDetailsForm details) {
        Object owned = session.getAttribute(OWNED_SUBMISSIONS_SESSION_KEY);
        if (owned instanceof java.util.Set<?> set && set.contains(submissionId)) return true;
        if (!answerWriter.owns(submissionId, details.getRegistrationId(), details.getNic())) return false;
        rememberOwnership(session, submissionId);
        return true;
    }

    @SuppressWarnings("unchecked")
    private static void rememberOwnership(HttpSession session, Long submissionId) {
        Object owned = session.getAttribute(OWNED_SUBMISSIONS_SESSION_KEY);
        java.util.Set<Long> set;
        if (owned instanceof java.util.Set<?> existing) set = (java.util.Set<Long>) existing;
        else {
            set = java.util.concurrent.ConcurrentHashMap.newKeySet();
            session.setAttribute(OWNED_SUBMISSIONS_SESSION_KEY, set);
        }
        set.add(submissionId);
    }

    private static ExamStudentDetailsForm savedDetails(HttpSession session) {
        Object value = session.getAttribute(STUDENT_DETAILS_SESSION_KEY);
        return value instanceof ExamStudentDetailsForm details ? details : null;
    }

    private static ResultLookup savedResultLookup(HttpSession session) {
        Object value = session.getAttribute(RESULT_LOOKUP_SESSION_KEY);
        return value instanceof ResultLookup lookup ? lookup : null;
    }

    private static String safeReturnTo(String returnTo) {
        return returnTo != null && returnTo.matches("^/exam(?:/p/[A-Za-z0-9-]+)?$") ? returnTo : "/exam";
    }


    private record ResultLookup(String registrationId, String nic) implements java.io.Serializable {}
}

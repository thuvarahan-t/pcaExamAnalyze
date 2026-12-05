(function () {
  "use strict";

  var body = document.body;
  var sheet = document.getElementById("answerSheet");
  var form = document.getElementById("submitForm");
  if (!sheet || !form) return;

  var submission = body.dataset.submission;
  var total = Number(body.dataset.total || 0);
  var remaining = Number(body.dataset.remaining || -1);
  var deadline = remaining < 0 ? null : Date.now() + remaining * 1000;
  var timerTick = null;
  var timerExpired = false;
  var csrf = form.querySelector('input[name="_csrf"]');
  var saveState = document.getElementById("saveState");
  var timer = document.getElementById("examTimer");
  var storageKey = "pca-mcq-session-" + submission;
  var endpoint = "/exam/session/" + submission;
  var finalKey = "pca-mcq-final-" + submission;
  var finalSnapshot = readFinalSnapshot();
  var submitting = false;
  var submitClosed = false;
  var refreshInFlight = null;

  var paperDialog = document.getElementById("paperPreviewDialog");
  var paperOpen = document.getElementById("paperPreviewOpen");
  var paperClose = document.getElementById("paperPreviewClose");
  if (paperDialog && paperOpen) paperOpen.addEventListener("click", function () {
    var frame = paperDialog.querySelector("iframe[data-src]");
    if (frame && !frame.src) frame.src = frame.dataset.src;
    paperDialog.showModal();
  });
  if (paperDialog && paperClose) paperClose.addEventListener("click", function () { paperDialog.close(); });
  if (paperDialog) paperDialog.addEventListener("click", function (event) {
    if (event.target === paperDialog) paperDialog.close();
  });

  function current() {
    var answers = {};
    sheet.querySelectorAll('input[type="radio"]:checked').forEach(function (input) {
      answers[input.name.substring(1)] = Number(input.value);
    });
    return answers;
  }

  function readFinalSnapshot() {
    try {
      var snapshot = JSON.parse(localStorage.getItem(finalKey) || "null");
      if (!snapshot || !snapshot.answers || Object.keys(snapshot.answers).length !== total) return null;
      for (var question = 1; question <= total; question++) {
        var answer = snapshot.answers[question];
        if (answer !== null && (!Number.isInteger(answer) || answer < 1)) return null;
      }
      return snapshot;
    } catch (error) { return null; }
  }

  function captureFinalSnapshot() {
    var selected = current();
    var answers = {};
    for (var question = 1; question <= total; question++) {
      answers[question] = selected[question] == null ? null : selected[question];
    }
    var times = typeof window.PcaExamExtras === "function" ? window.PcaExamExtras() : null;
    return { answers: answers, times: times };
  }

  function answersMatch(expected, saved) {
    if (!saved || typeof saved !== "object" || Object.keys(saved).length !== total) return false;
    return Object.keys(expected).every(function (question) {
      return Object.prototype.hasOwnProperty.call(saved, question) && expected[question] === saved[question];
    });
  }

  function clearConfirmedDraft() {
    var stored = readFinalSnapshot();
    if (!stored || !answersMatch(finalSnapshot.answers, stored.answers)) return;
    try {
      [storageKey, pendingKey, finalKey].forEach(function (key) { localStorage.removeItem(key); });
    } catch (error) { /* The server already confirmed the submission. */ }
  }

  function lockAnswers() {
    sheet.querySelectorAll("input").forEach(function (input) { input.disabled = true; });
  }

  function update() {
    var answered = Object.keys(current()).length;
    var percentage = total ? Math.round(answered * 100 / total) : 0;
    document.getElementById("progressCopy").textContent = answered + " of " + total + " answered";
    document.getElementById("progressPercent").textContent = percentage + "%";
    document.getElementById("progressFill").style.width = percentage + "%";
    document.getElementById("dockAnswered").textContent = answered;
    document.getElementById("dockUnanswered").textContent = Math.max(0, total - answered);
  }

  function localSave() {
    try { localStorage.setItem(storageKey, JSON.stringify(current())); } catch (error) { /* Storage is optional. */ }
  }

  // ---- Pending queue: the browser is the source of truth until the server confirms each answer. ----
  // Every click is written to localStorage first, then sent on its own. An entry is removed only
  // when the server confirms that exact version, and failures are retried with backoff.
  var pendingKey = "pca-mcq-pending-" + submission;
  var BACKOFF = [1000, 2000, 4000, 8000, 10000];
  var pending = loadPending();
  var versionCounter = 0;
  var flushing = false;
  var retryTimer = null;
  var retryStep = 0;
  var rejected = {};

  function loadPending() {
    try {
      var raw = JSON.parse(localStorage.getItem(pendingKey) || "{}");
      return raw && typeof raw === "object" ? raw : {};
    } catch (error) { return {}; }
  }

  function savePending() {
    try { localStorage.setItem(pendingKey, JSON.stringify(pending)); } catch (error) { /* Storage is optional. */ }
  }

  function pendingCount() { return Object.keys(pending).length; }

  function showSaveState() {
    if (finalSnapshot || submitting) return;
    var count = pendingCount();
    var rejectedCount = Object.keys(rejected).length;
    saveState.classList.toggle("save-warn", count > 0 || rejectedCount > 0);
    if (rejectedCount > 0) {
      saveState.innerHTML = '<i class="bi bi-exclamation-triangle"></i> Some answers were not accepted by autosave';
    } else if (count > 0) {
      saveState.innerHTML = '<i class="bi bi-cloud-slash"></i> ' + count + (count === 1 ? " answer" : " answers") +
        ' not saved yet' + (retryTimer || flushing ? " - saving..." : " - check your connection");
    } else {
      saveState.innerHTML = '<i class="bi bi-cloud-check"></i> Saved';
    }
  }

  function fetchJson(url, options) {
    var controller = typeof AbortController === "function" ? new AbortController() : null;
    if (controller) options.signal = controller.signal;
    var timer;
    var timeout = new Promise(function (resolve, reject) {
      timer = window.setTimeout(function () {
        if (controller) controller.abort();
        reject(new Error("Exam request timed out"));
      }, 15000);
    });
    var request = fetch(url, options).then(function (response) {
      return response.json().catch(function () { return {}; }).then(function (json) {
        return { status: response.status, json: json || {} };
      });
    });
    return Promise.race([request, timeout]).finally(function () { window.clearTimeout(timer); });
  }

  function refreshCsrf() {
    if (!refreshInFlight) {
      refreshInFlight = fetchJson(endpoint + "/csrf", {
        cache: "no-store",
        headers: { "Accept": "application/json" }
      }).then(function (result) {
        if (result.status >= 500 || result.status === 429) throw new Error("Could not refresh the exam session");
        var credentials = result.json;
        if (result.status !== 200 || typeof credentials.parameterName !== "string" ||
            typeof credentials.token !== "string") return false;
        csrf = { name: credentials.parameterName, value: credentials.token };
        return true;
      }).finally(function () { refreshInFlight = null; });
    }
    return refreshInFlight;
  }

  function answerRequest(data, mayRefresh) {
    if (csrf) data.set(csrf.name, csrf.value);
    return fetchJson(endpoint + "/answer", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: data.toString()
    }).then(function (response) {
      if (response.status !== 403 || !mayRefresh || finalSnapshot) return response;
      return refreshCsrf().then(function (refreshed) {
        return refreshed && !finalSnapshot ? answerRequest(data, false) : response;
      });
    });
  }

  function singleAnswerRequest(question, option) {
    var data = new URLSearchParams();
    data.append("question", String(question));
    if (option == null) data.append("clear", "true"); else data.append("option", String(option));
    return answerRequest(data, true);
  }

  function scheduleRetry() {
    window.clearTimeout(retryTimer);
    var delay = BACKOFF[Math.min(retryStep, BACKOFF.length - 1)];
    retryStep++;
    retryTimer = window.setTimeout(function () { retryTimer = null; flush(); }, delay);
    showSaveState();
  }

  function flush() {
    if (flushing || finalSnapshot || (deadline !== null && Date.now() >= deadline)) return;
    var question = Object.keys(pending).find(function (key) { return rejected[key] !== pending[key].v; });
    if (!question) { showSaveState(); return; }
    window.clearTimeout(retryTimer);
    retryTimer = null;
    flushing = true;
    var entry = pending[question];
    showSaveState();
    singleAnswerRequest(question, entry.o).then(function (response) {
      if (response.status === 422) {
        if (pending[question] && pending[question].v === entry.v) rejected[question] = entry.v;
        flushing = false;
        flush();
        return;
      }
      if (response.status !== 200 || response.json.saved !== true) {
        throw new Error("The server did not confirm autosave");
      }
      if (finalSnapshot) { flushing = false; return; }
      // Remove only if the student has not changed this question while the request was in flight.
      if (pending[question] && pending[question].v === entry.v) {
        delete pending[question];
        savePending();
      }
      retryStep = 0;
      flushing = false;
      flush();
    }).catch(function () {
      flushing = false;
      if (!finalSnapshot) scheduleRetry();
    });
  }

  function enqueue(question, option) {
    versionCounter++;
    delete rejected[question];
    pending[question] = { o: option, v: versionCounter };
    savePending();
    showSaveState();
    flush();
  }

  window.addEventListener("online", function () {
    if (finalSnapshot) { submitNow(false); return; }
    retryStep = 0;
    flush();
  });
  document.addEventListener("visibilitychange", function () {
    if (document.visibilityState !== "visible") return;
    tick();
    if (pendingCount()) { retryStep = 0; flush(); }
  });

  // Time per question (step-mode exams only, from exam-step.js) goes through its own cheap endpoint, at most
  // once a minute and never while answers are waiting to be saved. It is analytics only and best effort:
  // the final submit carries the full totals, so a missed sync loses nothing.
  var TIMES_INTERVAL_MS = 60000;
  var lastTimesSync = 0;
  var timesInFlight = false;

  function syncTimes(force) {
    if (finalSnapshot || submitting || timesInFlight || typeof window.PcaExamExtras !== "function") return;
    if (!force && (Date.now() - lastTimesSync < TIMES_INTERVAL_MS || pendingCount() > 0 || flushing)) return;
    var extras = window.PcaExamExtras();
    if (!extras || !Object.keys(extras).length) return;
    var data = new URLSearchParams();
    Object.keys(extras).forEach(function (key) { data.append(key, String(extras[key])); });
    if (csrf) data.append(csrf.name, csrf.value);
    timesInFlight = true;
    lastTimesSync = Date.now();
    fetch("/exam/session/" + submission + "/times", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: data.toString()
    }).catch(function () { /* Best effort. */ }).then(function () { timesInFlight = false; });
  }

  function showSubmissionLoader(timeUp) {
    var tips = [
      "Stay calm - your marked answers are being secured.",
      "A careful final review is more valuable than a rushed change.",
      "Read command words closely: calculate, identify and explain are different.",
      "Eliminating impossible options is a powerful MCQ strategy.",
      "Consistent practice turns difficult questions into familiar patterns."
    ];
    var tipIndex = Math.floor(Math.random() * tips.length);
    var overlay = document.createElement("div");
    overlay.className = "exam-submit-loader";
    overlay.setAttribute("role", "status");
    overlay.setAttribute("aria-live", "polite");
    overlay.innerHTML = '<section class="exam-submit-loader-card">' +
      '<div class="submit-loader-orbit" aria-hidden="true"><span></span><i class="bi bi-check2-square"></i></div>' +
      '<h2>' + (timeUp ? "Time is up - submitting your paper" : "Submitting your paper") + '</h2>' +
      '<p class="submit-loader-progress">Preparing your answers...</p>' +
      '<div class="submit-loader-track"><span></span></div>' +
      '<div class="submit-loader-tip"><i class="bi bi-lightbulb-fill"></i><div><strong>Quick exam tip</strong><span></span></div></div>' +
      '<small>Please keep this page open.</small></section>';
    var progress = overlay.querySelector(".submit-loader-progress");
    var fill = overlay.querySelector(".submit-loader-track span");
    var tip = overlay.querySelector(".submit-loader-tip span");
    tip.textContent = tips[tipIndex];
    document.body.appendChild(overlay);
    document.body.classList.add("exam-submit-busy");
    var tipTimer = window.setInterval(function () {
      tipIndex = (tipIndex + 1) % tips.length;
      tip.classList.remove("tip-in");
      window.requestAnimationFrame(function () {
        tip.textContent = tips[tipIndex];
        tip.classList.add("tip-in");
      });
    }, 2400);
    return {
      message: function (text) {
        progress.textContent = text;
      },
      finishing: function () {
        progress.textContent = "Preparing your result page...";
        fill.style.width = "100%";
      },
      close: function () {
        window.clearInterval(tipTimer);
        overlay.remove();
        document.body.classList.remove("exam-submit-busy");
      }
    };
  }

  if (finalSnapshot) {
    sheet.querySelectorAll('input[type="radio"]').forEach(function (input) {
      input.checked = finalSnapshot.answers[input.name.substring(1)] === Number(input.value);
    });
    lockAnswers();
  } else {
    try {
      // Older drafts may predate the pending queue. For current drafts, only unacknowledged
      // edits can override newer answers from the server.
      var local = localStorage.getItem(pendingKey) === null ? JSON.parse(localStorage.getItem(storageKey) || "{}") : {};
      Object.keys(local).forEach(function (question) {
        if (Object.prototype.hasOwnProperty.call(pending, question)) return;
        var input = document.getElementById("q" + question + "o" + local[question]);
        if (input && !input.checked) {
          input.checked = true;
          versionCounter++;
          pending[question] = { o: Number(local[question]), v: versionCounter };
        }
      });
      sheet.querySelectorAll('input[type="radio"]').forEach(function (input) {
        var entry = pending[input.name.substring(1)];
        if (entry) input.checked = entry.o === Number(input.value);
      });
      Object.values(pending).forEach(function (entry) {
        versionCounter = Math.max(versionCounter, Number(entry.v) || 0);
      });
      savePending();
    } catch (error) { /* Ignore invalid local cache. */ }
  }

  sheet.addEventListener("change", function (event) {
    if (finalSnapshot || !event.target.matches('input[type="radio"]')) return;
    localSave();
    update();
    enqueue(event.target.name.substring(1), event.target.checked ? Number(event.target.value) : null);
  });

  function finishRequest(snapshot, mayRefresh) {
    var data = new URLSearchParams();
    data.set("snapshot", "1");
    Object.keys(snapshot.answers).forEach(function (question) {
      var answer = snapshot.answers[question];
      data.set("q" + question, answer == null ? "" : String(answer));
    });
    if (snapshot.times) {
      Object.keys(snapshot.times).forEach(function (key) { data.set(key, String(snapshot.times[key])); });
    }
    if (csrf) data.set(csrf.name, csrf.value);
    return fetchJson(endpoint + "/finish", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded", "Accept": "application/json" },
      body: data.toString()
    }).then(function (result) {
      if (result.status !== 403 || !mayRefresh) return result;
      return refreshCsrf().then(function (refreshed) {
        return refreshed ? finishRequest(snapshot, false) : result;
      });
    });
  }

  function sealFinalSnapshot() {
    if (finalSnapshot) return true;
    var candidate = captureFinalSnapshot();
    var otherTab = readFinalSnapshot();
    if (otherTab && !answersMatch(candidate.answers, otherTab.answers)) {
      saveState.textContent = "This paper is already pending in another tab. Continue there to confirm its answers.";
      return false;
    }
    finalSnapshot = otherTab || candidate;
    try { localStorage.setItem(finalKey, JSON.stringify(finalSnapshot)); }
    catch (error) { /* In this tab we can still submit and retry the frozen choices. */ }
    return true;
  }

  function submitNow(auto) {
    if (submitting || submitClosed || !sealFinalSnapshot()) return;
    window.clearTimeout(retryTimer);
    retryTimer = null;
    lockAnswers();

    var submitButton = form.querySelector(".submit-button");
    var loader = showSubmissionLoader(auto);
    submitting = true;
    submitButton.disabled = true;
    submitButton.textContent = "Verifying answers…";
    saveState.textContent = "Checking that the server saved your final answers…";

    var attempts = 0;

    function stop(message, terminal) {
      loader.close();
      submitting = false;
      submitClosed = terminal;
      submitButton.disabled = terminal;
      submitButton.textContent = terminal ? "Submission needs review" : "Retry submission";
      saveState.classList.add("save-warn");
      saveState.textContent = message;
    }

    function retry(message, mismatch) {
      attempts++;
      if (attempts >= 25) {
        var failure = mismatch ? "Stored answers did not match. Keep this tab open and contact your teacher."
          : "Submission not confirmed. Keep this tab open and retry when the connection returns.";
        stop(failure, mismatch === true);
        return;
      }
      loader.message(message);
      saveState.textContent = "Pending confirmation. Keep this tab open.";
      var delay = BACKOFF[Math.min(attempts - 1, BACKOFF.length - 1)] + Math.floor(Math.random() * 1000);
      window.setTimeout(attempt, delay);
    }

    function attempt() {
      finishRequest(finalSnapshot, true).then(function (result) {
        var response = result.json;
        if (result.status === 200 && response.status === "SUBMITTED" &&
            answersMatch(finalSnapshot.answers, response.answers) &&
            typeof response.redirect === "string" && response.redirect.startsWith("/exam/p/")) {
          clearConfirmedDraft();
          loader.finishing();
          window.location.href = response.redirect;
          return;
        }
        if (response.status === "NEEDS_REVIEW" || response.status === "CONFLICT" || response.status === "CLOSED") {
          stop(response.message || "The server could not verify this answer set. Keep this tab open and contact your teacher.", true);
          return;
        }
        if (result.status === 400 || result.status === 422) {
          stop(response.message || "The server could not accept this answer set. Keep this tab open and contact your teacher.", false);
          return;
        }
        if (result.status === 403) {
          stop("Your session could not be restored. Keep this tab open and retry after accessing your exam details again.", false);
          return;
        }
        retry(result.status === 200 ? "The server has not confirmed every choice. Checking again…" : "Connection interrupted. Retrying…",
            result.status === 200);
      }).catch(function () {
        retry("Connection interrupted. Retrying…");
      });
    }

    attempt();
  }

  form.addEventListener("submit", function (event) {
    event.preventDefault();
    if (submitting || submitClosed) return;
    if (finalSnapshot) { submitNow(false); return; }

    var answered = Object.keys(current()).length;
    window.PcaDialog.confirm(
      "You answered " + answered + " of " + total + " questions. " + (total - answered) +
      " questions are unanswered. Your paper is final once the server confirms these choices.",
      { title: "Submit your paper?", acceptText: "Submit Paper" }
    ).then(function (approved) {
      if (approved) submitNow(false);
    });
  });

  function tick() {
    if (deadline === null) {
      document.getElementById("timerText").textContent = "No limit";
      return;
    }
    window.clearTimeout(timerTick);
    var secondsLeft = Math.max(0, Math.ceil((deadline - Date.now()) / 1000));
    var minutes = Math.floor(secondsLeft / 60);
    var seconds = secondsLeft % 60;
    document.getElementById("timerText").textContent = String(minutes).padStart(2, "0") + ":" + String(seconds).padStart(2, "0");
    timer.classList.toggle("warning", secondsLeft <= 600 && secondsLeft > 120);
    timer.classList.toggle("danger", secondsLeft <= 120);
    if (secondsLeft === 0) {
      if (timerExpired || finalSnapshot) return;
      timerExpired = true;
      lockAnswers();
      if (!sealFinalSnapshot()) return;
      saveState.textContent = "Time is up. Verifying your final answers…";
      document.querySelectorAll(".pca-dialog-overlay").forEach(function (overlay) { overlay.remove(); });
      // Freeze at the cutoff. Spread only the network requests.
      window.setTimeout(function () { submitNow(true); }, Math.floor(Math.random() * 3000));
      return;
    }
    timerTick = window.setTimeout(tick, 1000);
  }

  window.PcaExamSession = {
    save: function () { syncTimes(false); },
    isSubmitting: function () { return submitting || finalSnapshot !== null; }
  };

  update();
  if (finalSnapshot) window.setTimeout(function () { submitNow(false); }, 0);
  else {
    form.querySelector(".submit-button").disabled = false;
    flush();
  }
  tick();
})();

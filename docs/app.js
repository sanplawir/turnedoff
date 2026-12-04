(function () {
  "use strict";

  var copyBtn = document.getElementById("copy-sha256");
  var hashEl = document.getElementById("sha256-value");
  var downloadLinks = document.querySelectorAll("[data-apk-download]");
  var versionBadge = document.getElementById("version-label");
  var releaseNotesEl = document.getElementById("release-notes-text");

  if (copyBtn && hashEl) {
    copyBtn.addEventListener("click", function () {
      var hashText = (hashEl.textContent || "").trim();
      if (!hashText || !navigator.clipboard) return;
      navigator.clipboard.writeText(hashText).then(function () {
        var original = copyBtn.textContent;
        copyBtn.textContent = "Copied!";
        setTimeout(function () {
          copyBtn.textContent = original;
        }, 1800);
      });
    });
  }

  // Keep page metadata synced with same-origin version.json manifest
  fetch("./version.json", { cache: "no-cache" })
    .then(function (res) {
      if (!res.ok) return null;
      return res.json();
    })
    .then(function (data) {
      if (!data || typeof data.downloadUrl !== "string") return;
      if (!data.downloadUrl.startsWith("https://github.com/sanplawir/turnedoff/")) return;

      downloadLinks.forEach(function (link) {
        link.setAttribute("href", data.downloadUrl);
      });
      if (versionBadge && typeof data.versionName === "string") {
        versionBadge.textContent = "v" + data.versionName;
      }
      if (hashEl && typeof data.sha256 === "string" && data.sha256.length === 64) {
        hashEl.textContent = data.sha256;
      }
      if (releaseNotesEl && typeof data.releaseNotes === "string") {
        releaseNotesEl.textContent = data.releaseNotes;
      }
    })
    .catch(function () {
      // Static fallback attributes in HTML remain active
    });
})();

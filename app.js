// Mobile menu toggle
const navToggle = document.getElementById("navToggle");
const navLinks = document.getElementById("navLinks");

if (navToggle && navLinks) {
  navToggle.addEventListener("click", () => {
    const open = navLinks.classList.toggle("open");
    navToggle.setAttribute("aria-expanded", String(open));
  });

  navLinks.querySelectorAll("a").forEach((link) => {
    link.addEventListener("click", () => {
      navLinks.classList.remove("open");
      navToggle.setAttribute("aria-expanded", "false");
    });
  });
}

// Top scroll progress bar
const scrollProgress = document.getElementById("scrollProgress");
function updateScrollProgress() {
  if (!scrollProgress) return;
  const maxScroll = document.documentElement.scrollHeight - window.innerHeight;
  const pct = maxScroll > 0 ? Math.min(100, (window.scrollY / maxScroll) * 100) : 0;
  scrollProgress.style.width = `${pct.toFixed(1)}%`;
}
window.addEventListener("scroll", updateScrollProgress, { passive: true });
updateScrollProgress();

// Scroll reveal animations
const revealEls = document.querySelectorAll(".reveal, .reveal-zoom");
if ("IntersectionObserver" in window) {
  const observer = new IntersectionObserver(
    (entries) => {
      entries.forEach((entry) => {
        if (entry.isIntersecting) {
          entry.target.classList.add("is-visible");
          observer.unobserve(entry.target);
        }
      });
    },
    { threshold: 0.12, rootMargin: "0px 0px -24px 0px" }
  );
  revealEls.forEach((el) => observer.observe(el));
} else {
  revealEls.forEach((el) => el.classList.add("is-visible"));
}

// Subtle 3D tilt animation on desktop Claymorphism cards
if (window.matchMedia("(hover: hover) and (pointer: fine)").matches) {
  document.querySelectorAll(".clay-card").forEach((card) => {
    card.addEventListener("mousemove", (e) => {
      const rect = card.getBoundingClientRect();
      const x = (e.clientX - rect.left) / rect.width - 0.5;
      const y = (e.clientY - rect.top) / rect.height - 0.5;
      card.style.transform = `translateY(-6px) perspective(700px) rotateX(${(-y * 6).toFixed(2)}deg) rotateY(${(x * 6).toFixed(2)}deg)`;
    });
    card.addEventListener("mouseleave", () => {
      card.style.transform = "";
    });
  });
}

// Interactive Clay phone preview (fare presets + Ride Helper ON/OFF)
const previewFareChip = document.getElementById("previewFareChip");
const presetButtons = document.querySelectorAll(".preset-btn");
presetButtons.forEach((btn) => {
  btn.addEventListener("click", () => {
    presetButtons.forEach((b) => b.classList.remove("active"));
    btn.classList.add("active");
    if (previewFareChip) {
      previewFareChip.textContent = `Active: ₹${btn.dataset.fare}`;
    }
  });
});

const previewToggleCard = document.getElementById("previewToggleCard");
const previewToggleTitle = document.getElementById("previewToggleTitle");
const previewToggleSub = document.getElementById("previewToggleSub");
const previewStatusPill = document.getElementById("previewStatusPill");

if (previewToggleCard) {
  previewToggleCard.addEventListener("click", () => {
    const isOn = previewToggleCard.classList.toggle("is-on");
    previewToggleCard.classList.toggle("is-off", !isOn);
    previewToggleCard.setAttribute("aria-pressed", String(isOn));
    if (previewToggleTitle) {
      previewToggleTitle.textContent = isOn ? "Ride Helper ON" : "Ride Helper OFF";
    }
    if (previewToggleSub) {
      previewToggleSub.textContent = isOn ? "Filtering rides above target" : "Tap to turn ON";
    }
    if (previewStatusPill) {
      previewStatusPill.textContent = isOn ? "● ACTIVE" : "● STANDBY";
      previewStatusPill.style.color = isOn ? "#5cf29b" : "#facc15";
    }
  });
}

// Auto-sync latest APK release metadata from both GitHub Releases repos
async function syncRepoRelease(repoSlug, btnId, labelId, labelPrefix, updateSharedBadges) {
  const apiUrl = `https://api.github.com/repos/${repoSlug}/releases/latest`;
  try {
    const res = await fetch(apiUrl, { headers: { Accept: "application/vnd.github+json" } });
    if (!res.ok) return;
    const data = await res.json();
    const tag = data.tag_name || "v1.0.34";
    const apkAsset = Array.isArray(data.assets)
      ? data.assets.find((a) => typeof a.name === "string" && a.name.toLowerCase().endsWith(".apk"))
      : null;

    const btn = document.getElementById(btnId);
    const label = document.getElementById(labelId);
    if (label) label.textContent = `${labelPrefix} (${tag})`;
    if (apkAsset && apkAsset.browser_download_url && btn) {
      btn.href = apkAsset.browser_download_url;
    }

    if (updateSharedBadges) {
      const heroBadge = document.getElementById("heroVersionBadge");
      const releaseBadge = document.getElementById("releaseTagBadge");
      const sizeBadge = document.getElementById("apkSizeBadge");
      const updatedText = document.getElementById("apkUpdatedText");

      if (heroBadge) heroBadge.textContent = `${tag} Latest Release • Verified & Signed`;
      if (releaseBadge) releaseBadge.textContent = `Latest Release: ${tag} • Verified Shield`;

      if (apkAsset && sizeBadge && typeof apkAsset.size === "number") {
        const mb = (apkAsset.size / (1024 * 1024)).toFixed(1);
        sizeBadge.textContent = `Signed APK • ${mb} MB`;
      }

      const rawDate = (apkAsset && apkAsset.updated_at) || data.published_at;
      if (updatedText && rawDate) {
        const dt = new Date(rawDate);
        if (!Number.isNaN(dt.getTime())) {
          const formatted = new Intl.DateTimeFormat("en-IN", {
            timeZone: "Asia/Kolkata",
            day: "2-digit",
            month: "short",
            year: "numeric",
            hour: "numeric",
            minute: "2-digit",
            hour12: true
          }).format(dt);
          updatedText.textContent = `Last updated: ${formatted} IST`;
        }
      }
    }
  } catch (_) {
    // Keep default fallback URL
  }
}

syncRepoRelease("garjevasant/RideHelper", "directApkBtn", "directApkLabel", "Download Ride Helper", true);
syncRepoRelease("garjevasant/RideHelpers", "assistantApkBtn", "assistantApkLabel", "Download Ride Helpers", false);

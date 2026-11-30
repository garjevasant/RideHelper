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
      previewToggleSub.textContent = isOn ? "Auto-accepting above target" : "Tap to turn ON";
    }
    if (previewStatusPill) {
      previewStatusPill.textContent = isOn ? "● ACTIVE" : "● STANDBY";
      previewStatusPill.style.color = isOn ? "#5cf29b" : "#facc15";
    }
  });
}

// Auto-sync latest APK release metadata from GitHub Releases API
(async function loadLatestRelease() {
  const apiUrl = "https://api.github.com/repos/garjevasant/RideHelper/releases/latest";
  try {
    const res = await fetch(apiUrl, { headers: { Accept: "application/vnd.github+json" } });
    if (!res.ok) return;
    const data = await res.json();
    const tag = data.tag_name || "v2.3";
    const apkAsset = Array.isArray(data.assets)
      ? data.assets.find((a) => typeof a.name === "string" && a.name.toLowerCase().endsWith(".apk"))
      : null;

    const heroBadge = document.getElementById("heroVersionBadge");
    const releaseBadge = document.getElementById("releaseTagBadge");
    const directBtn = document.getElementById("directApkBtn");
    const directLabel = document.getElementById("directApkLabel");
    const sizeBadge = document.getElementById("apkSizeBadge");
    const updatedText = document.getElementById("apkUpdatedText");

    if (heroBadge) heroBadge.textContent = `${tag} Latest Release • Verified & Signed`;
    if (releaseBadge) releaseBadge.textContent = `Latest Release: ${tag} • Verified Shield`;
    if (directLabel) directLabel.textContent = `Download Latest APK (${tag})`;

    if (apkAsset && apkAsset.browser_download_url && directBtn) {
      directBtn.href = apkAsset.browser_download_url;
      if (sizeBadge && typeof apkAsset.size === "number") {
        const mb = (apkAsset.size / (1024 * 1024)).toFixed(1);
        sizeBadge.textContent = `Signed APK • ${mb} MB`;
      }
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
  } catch (_) {
    // Keep default v2.3 release fallback URL
  }
})();

// Animated 1,500+ trusted customer counter
(function initCountUps() {
  const counters = document.querySelectorAll(".count-up");
  if (!counters.length) return;

  const animateCounter = (el) => {
    const target = Number(el.dataset.target || "1500");
    const suffix = el.dataset.suffix || "";
    const duration = 1300;
    const start = performance.now();
    const step = (now) => {
      const t = Math.min(1, (now - start) / duration);
      const eased = 1 - Math.pow(1 - t, 3);
      const current = Math.round(target * eased);
      el.textContent = `${current.toLocaleString("en-IN")}${suffix}`;
      if (t < 1) requestAnimationFrame(step);
    };
    requestAnimationFrame(step);
  };

  if ("IntersectionObserver" in window) {
    const obs = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (entry.isIntersecting) {
            animateCounter(entry.target);
            obs.unobserve(entry.target);
          }
        });
      },
      { threshold: 0.35 }
    );
    counters.forEach((el) => obs.observe(el));
  } else {
    counters.forEach(animateCounter);
  }
})();

// Continuous smooth animated sliding customer reviews carousel
(function initReviewsSlider() {
  const slider = document.getElementById("reviewsSlider");
  const track = document.getElementById("reviewsTrack");
  const prevBtn = document.getElementById("reviewsPrev");
  const nextBtn = document.getElementById("reviewsNext");
  const dotsWrap = document.getElementById("reviewsDots");
  if (!slider || !track) return;

  const originalCards = Array.from(track.querySelectorAll(".review-card"));
  if (!originalCards.length) return;

  // Duplicate cards once for seamless infinite loop
  originalCards.forEach((card) => {
    const clone = card.cloneNode(true);
    clone.setAttribute("aria-hidden", "true");
    track.appendChild(clone);
  });

  let offset = 0;
  let paused = false;
  let lastTs = 0;
  const speedPxPerSec = 42;

  const getStep = () => (originalCards[0].offsetWidth || 340) + 18;
  const getLoopWidth = () => originalCards.length * getStep();

  if (dotsWrap) {
    dotsWrap.innerHTML = "";
    originalCards.forEach((_, i) => {
      const dot = document.createElement("button");
      dot.type = "button";
      dot.className = `reviews-dot${i === 0 ? " active" : ""}`;
      dot.setAttribute("aria-label", `Jump to review ${i + 1}`);
      dot.addEventListener("click", () => {
        offset = i * getStep();
        updateDots();
      });
      dotsWrap.appendChild(dot);
    });
  }

  const updateDots = () => {
    if (!dotsWrap) return;
    const step = getStep();
    const activeIdx = Math.floor((offset + step * 0.4) / step) % originalCards.length;
    dotsWrap.querySelectorAll(".reviews-dot").forEach((dot, i) => {
      dot.classList.toggle("active", i === activeIdx);
    });
  };

  const tick = (ts) => {
    if (!lastTs) lastTs = ts;
    const dt = Math.min(0.05, (ts - lastTs) / 1000);
    lastTs = ts;

    const loopWidth = getLoopWidth();
    if (!paused && loopWidth > 0) {
      offset += speedPxPerSec * dt;
      if (offset >= loopWidth) offset -= loopWidth;
      track.style.transform = `translate3d(-${offset.toFixed(2)}px, 0, 0)`;
      updateDots();
    }
    requestAnimationFrame(tick);
  };

  if (prevBtn) {
    prevBtn.addEventListener("click", () => {
      const loopWidth = getLoopWidth();
      offset -= getStep();
      if (offset < 0) offset += loopWidth;
      track.style.transform = `translate3d(-${offset.toFixed(2)}px, 0, 0)`;
      updateDots();
    });
  }

  if (nextBtn) {
    nextBtn.addEventListener("click", () => {
      const loopWidth = getLoopWidth();
      offset += getStep();
      if (offset >= loopWidth) offset -= loopWidth;
      track.style.transform = `translate3d(-${offset.toFixed(2)}px, 0, 0)`;
      updateDots();
    });
  }

  slider.addEventListener("mouseenter", () => { paused = true; });
  slider.addEventListener("mouseleave", () => { paused = false; lastTs = 0; });
  slider.addEventListener("touchstart", () => { paused = true; }, { passive: true });
  slider.addEventListener("touchend", () => { paused = false; lastTs = 0; }, { passive: true });

  requestAnimationFrame(tick);
})();

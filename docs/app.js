(() => {
  const SAMPLES = {
    radio: {
      badge: "RADIO · 电台节目",
      en: "Welcome back to Vice City FM, keeping the coast alive all night long.",
      zh: "欢迎回到罪恶城调频，整夜为你点亮海岸线。"
    },
    music: {
      badge: "MUSIC · 电台音乐",
      en: "Driving down Ocean Beach under neon skies, chasing the midnight tide.",
      zh: "霓虹夜空下驰骋海滨大道，追逐午夜涨落的潮汐。"
    },
    npc: {
      badge: "NPC · 路人对话",
      en: "Hey, watch where you're swinging that thing around here!",
      zh: "喂，在这儿晃悠可看着点儿，别碰着人！"
    },
    police: {
      badge: "POLICE · 警用电台",
      en: "All units, suspect heading northbound on Bayshore Avenue in a dark coupe.",
      zh: "各单位注意，嫌疑人驾驶深色双门轿车沿湾岸大道向北逃窜。"
    }
  };

  const stage = document.getElementById("subtitle-stage");
  const badge = document.getElementById("preview-badge");
  const enEl = document.getElementById("preview-en");
  const zhEl = document.getElementById("preview-zh");
  const pills = Array.from(document.querySelectorAll(".type-pill[data-preview]"));

  function setPreview(type) {
    const sample = SAMPLES[type];
    if (!sample || !stage || !badge || !enEl || !zhEl) return;
    stage.dataset.type = type;
    badge.textContent = sample.badge;
    enEl.textContent = sample.en;
    zhEl.textContent = sample.zh;
    for (const pill of pills) {
      const active = pill.dataset.preview === type;
      pill.setAttribute("aria-pressed", active ? "true" : "false");
    }
  }

  for (const pill of pills) {
    pill.addEventListener("click", () => {
      setPreview(pill.dataset.preview);
    });
  }

  const copyBtn = document.getElementById("copy-code-btn");
  const feedback = document.getElementById("copy-feedback");
  if (copyBtn && feedback) {
    copyBtn.addEventListener("click", async () => {
      const code = copyBtn.dataset.code || "cjbY";
      try {
        await navigator.clipboard.writeText(code);
        feedback.textContent = `已复制提取码 ${code}，可直接前往夸克网盘粘贴。`;
      } catch {
        feedback.textContent = `提取码为 ${code}，请手动复制使用。`;
      }
    });
  }
})();

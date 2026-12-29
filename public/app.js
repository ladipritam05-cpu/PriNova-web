// PriNova Frontend Script
// Connects cleanly to your Java backend at /api/health and /api/chat

const chatContainer = document.getElementById("chatContainer");
const chatMessages = document.getElementById("chatMessages");
const welcomeScreen = document.getElementById("welcomeScreen");
const chatForm = document.getElementById("chatForm");
const messageInput = document.getElementById("messageInput");
const sendBtn = document.getElementById("sendBtn");
const clearBtn = document.getElementById("clearBtn");
const statusPill = document.getElementById("statusPill");
const statusText = document.getElementById("statusText");
const modelLabel = document.getElementById("modelLabel");

let isStreaming = false;
let activeController = null;

// Conversation memory (sent to the server so PriNova remembers earlier messages)
const MAX_HISTORY_MESSAGES = 20;
let chatHistory = [];
let clearVersion = 0;

// --- Health Check (shows whether the AI backend is online) ---
async function checkHealth() {
  try {
    const res = await fetch("/api/health", { cache: "no-store" });
    if (!res.ok) throw new Error("Server error");
    const data = await res.json();

    const isCloud = data.provider === "gemini";
    const isOnline = Boolean(data.online ?? data.ollamaOnline);

    if (data.model) {
      modelLabel.textContent = `${isCloud ? "Cloud AI" : "Local AI"} · ${data.model}`;
    }

    if (isOnline) {
      statusPill.className = "status-pill online";
      statusText.textContent = isCloud ? "AI Online" : "Ollama Online";
    } else {
      statusPill.className = "status-pill offline";
      statusText.textContent = isCloud ? "API Key Missing" : "Ollama Offline";
    }
  } catch {
    statusPill.className = "status-pill offline";
    statusText.textContent = "Server Offline";
  }
}

// --- Safe HTML escaping (prevents XSS inside Markdown) ---
function escapeHtml(text) {
  return text
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

// --- Safe inline Markdown formatting ---
function formatInline(text) {
  // Extract inline code spans first so symbols inside backticks aren't modified
  const codeSpans = [];
  let safe = text.replace(/`([^`\n]+)`/g, (_, code) => {
    const index = codeSpans.push(code) - 1;
    return `\u0000CODE${index}\u0000`;
  });

  safe = escapeHtml(safe);

  // Links [label](https://...)
  safe = safe.replace(
    /\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g,
    '<a href="$2" target="_blank" rel="noopener noreferrer">$1</a>'
  );

  // Bold, Italic, Strikethrough
  safe = safe.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
  safe = safe.replace(/__([^_]+)__/g, "<strong>$1</strong>");
  safe = safe.replace(/~~([^~]+)~~/g, "<del>$1</del>");
  safe = safe.replace(/(^|[^*\w])\*([^*\n]+)\*(?!\*)/g, "$1<em>$2</em>");

  // Restore inline code spans
  safe = safe.replace(/\u0000CODE(\d+)\u0000/g, (_, i) => {
    return `<code class="inline-code">${escapeHtml(codeSpans[Number(i)])}</code>`;
  });

  return safe;
}

// --- Safe block-level Markdown parser (handles streaming unclosed code blocks) ---
function renderMarkdown(rawText) {
  if (!rawText) return "";

  const normalized = rawText.replace(/\r\n/g, "\n");
  const lines = normalized.split("\n");
  const html = [];

  let inCodeBlock = false;
  let codeLang = "";
  let codeLines = [];
  let inUl = false;
  let inOl = false;
  let paragraphLines = [];

  function flushParagraph() {
    if (paragraphLines.length === 0) return;
    html.push(`<p>${paragraphLines.map(formatInline).join("<br>")}</p>`);
    paragraphLines = [];
  }

  function closeLists() {
    if (inUl) {
      html.push("</ul>");
      inUl = false;
    }
    if (inOl) {
      html.push("</ol>");
      inOl = false;
    }
  }

  function flushCodeBlock() {
    const label = codeLang ? escapeHtml(codeLang) : "code";
    const escapedCode = escapeHtml(codeLines.join("\n"));
    html.push(
      `<div class="code-block">` +
        `<div class="code-header">` +
          `<span>${label}</span>` +
          `<button type="button" class="copy-code-btn">Copy</button>` +
        `</div>` +
        `<pre><code>${escapedCode}</code></pre>` +
      `</div>`
    );
    codeLang = "";
    codeLines = [];
  }

  for (const line of lines) {
    const fenceMatch = line.match(/^\s*```([\w#+-]*)\s*$/);
    if (fenceMatch) {
      if (!inCodeBlock) {
        flushParagraph();
        closeLists();
        inCodeBlock = true;
        codeLang = fenceMatch[1] || "";
        codeLines = [];
      } else {
        inCodeBlock = false;
        flushCodeBlock();
      }
      continue;
    }

    if (inCodeBlock) {
      codeLines.push(line);
      continue;
    }

    if (line.trim() === "") {
      flushParagraph();
      closeLists();
      continue;
    }

    // Horizontal rule
    if (/^\s*([-*_]){3,}\s*$/.test(line)) {
      flushParagraph();
      closeLists();
      html.push("<hr>");
      continue;
    }

    // Heading
    const headingMatch = line.match(/^(#{1,4})\s+(.+)$/);
    if (headingMatch) {
      flushParagraph();
      closeLists();
      const level = headingMatch[1].length;
      html.push(`<h${level}>${formatInline(headingMatch[2])}</h${level}>`);
      continue;
    }

    // Blockquote
    const quoteMatch = line.match(/^\s*>\s?(.*)$/);
    if (quoteMatch) {
      flushParagraph();
      closeLists();
      html.push(`<blockquote>${formatInline(quoteMatch[1])}</blockquote>`);
      continue;
    }

    // Unordered list
    const ulMatch = line.match(/^\s*[-*•]\s+(.+)$/);
    if (ulMatch) {
      flushParagraph();
      if (inOl) {
        html.push("</ol>");
        inOl = false;
      }
      if (!inUl) {
        html.push("<ul>");
        inUl = true;
      }
      html.push(`<li>${formatInline(ulMatch[1])}</li>`);
      continue;
    }

    // Ordered list
    const olMatch = line.match(/^\s*\d+[.)]\s+(.+)$/);
    if (olMatch) {
      flushParagraph();
      if (inUl) {
        html.push("</ul>");
        inUl = false;
      }
      if (!inOl) {
        html.push("<ol>");
        inOl = true;
      }
      html.push(`<li>${formatInline(olMatch[1])}</li>`);
      continue;
    }

    closeLists();
    paragraphLines.push(line);
  }

  flushParagraph();
  closeLists();

  // If still inside an unclosed ``` fence during streaming, render it cleanly
  if (inCodeBlock) {
    flushCodeBlock();
  }

  return html.join("");
}

// --- UI helpers ---
function scrollToBottom(force = false) {
  const distanceFromBottom =
    chatContainer.scrollHeight - chatContainer.scrollTop - chatContainer.clientHeight;
  if (force || distanceFromBottom < 120) {
    chatContainer.scrollTop = chatContainer.scrollHeight;
  }
}

function autoResizeInput() {
  messageInput.style.height = "auto";
  messageInput.style.height = Math.min(messageInput.scrollHeight, 160) + "px";
  updateSendButtonState();
}

function updateSendButtonState() {
  if (isStreaming) {
    sendBtn.disabled = false;
    sendBtn.classList.add("streaming");
    sendBtn.title = "Stop generating";
  } else {
    sendBtn.classList.remove("streaming");
    sendBtn.disabled = messageInput.value.trim().length === 0;
    sendBtn.title = "Send message (Enter)";
  }
}

function hideWelcome() {
  if (welcomeScreen && welcomeScreen.parentElement) {
    welcomeScreen.style.display = "none";
  }
}

function createBotAvatar() {
  const avatar = document.createElement("div");
  avatar.className = "avatar";
  avatar.setAttribute("aria-hidden", "true");
  avatar.innerHTML =
    '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" ' +
    'stroke-linecap="round" stroke-linejoin="round">' +
    '<path d="M12 3l1.9 5.1L19 10l-5.1 1.9L12 17l-1.9-5.1L5 10l5.1-1.9L12 3z" />' +
    "</svg>";
  return avatar;
}

function appendUserMessage(text) {
  hideWelcome();
  const row = document.createElement("div");
  row.className = "message-row user";

  const content = document.createElement("div");
  content.className = "message-content";

  const bubble = document.createElement("div");
  bubble.className = "bubble";
  bubble.textContent = text;

  content.appendChild(bubble);
  row.appendChild(content);
  chatMessages.appendChild(row);
  scrollToBottom(true);
}

function createAssistantMessage() {
  hideWelcome();
  const row = document.createElement("div");
  row.className = "message-row assistant";

  const content = document.createElement("div");
  content.className = "message-content";

  const bubble = document.createElement("div");
  bubble.className = "bubble markdown";
  bubble.innerHTML =
    '<div class="typing-dots" aria-label="PriNova is thinking">' +
    "<span></span><span></span><span></span></div>";

  const actions = document.createElement("div");
  actions.className = "message-actions";
  actions.style.display = "none";

  const copyBtn = document.createElement("button");
  copyBtn.type = "button";
  copyBtn.className = "action-btn";
  copyBtn.textContent = "Copy reply";

  actions.appendChild(copyBtn);
  content.appendChild(bubble);
  content.appendChild(actions);
  row.appendChild(createBotAvatar());
  row.appendChild(content);
  chatMessages.appendChild(row);
  scrollToBottom(true);

  let rawText = "";

  copyBtn.addEventListener("click", () => copyText(rawText, copyBtn, "Copy reply"));

  return {
    setText(text, streaming) {
      rawText = text;
      bubble.innerHTML = renderMarkdown(rawText);
      bubble.classList.toggle("streaming-cursor", Boolean(streaming));
      actions.style.display = streaming || !rawText ? "none" : "flex";
      scrollToBottom(false);
    },
    setError(message) {
      row.classList.add("error");
      bubble.classList.remove("streaming-cursor");
      bubble.textContent = message;
      actions.style.display = "none";
      scrollToBottom(true);
    },
    finish() {
      bubble.classList.remove("streaming-cursor");
      if (rawText) {
        bubble.innerHTML = renderMarkdown(rawText);
        actions.style.display = "flex";
      }
      scrollToBottom(false);
    }
  };
}

async function copyText(text, button, defaultLabel) {
  try {
    await navigator.clipboard.writeText(text);
    button.textContent = "Copied!";
    button.classList.add("copied");
    setTimeout(() => {
      button.textContent = defaultLabel;
      button.classList.remove("copied");
    }, 1500);
  } catch {
    button.textContent = "Copy failed";
    setTimeout(() => {
      button.textContent = defaultLabel;
    }, 1500);
  }
}

// Event delegation for Copy buttons inside generated Markdown code blocks
chatMessages.addEventListener("click", (event) => {
  const btn = event.target.closest(".copy-code-btn");
  if (!btn) return;
  const codeEl = btn.closest(".code-block")?.querySelector("pre code");
  if (!codeEl) return;
  copyText(codeEl.textContent, btn, "Copy");
});

// --- Send message & read streaming NDJSON response ---
async function sendMessage(textOverride) {
  const message = (textOverride ?? messageInput.value).trim();
  if (!message || isStreaming) return;

  messageInput.value = "";
  autoResizeInput();

  appendUserMessage(message);
  const botMsg = createAssistantMessage();

  isStreaming = true;
  activeController = new AbortController();
  const requestVersion = clearVersion;
  updateSendButtonState();

  let fullReply = "";
  let receivedAnyToken = false;

  try {
    const response = await fetch("/api/chat", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        message,
        history: chatHistory.slice(-MAX_HISTORY_MESSAGES)
      }),
      signal: activeController.signal
    });

    if (!response.ok) {
      let errMessage = `Request failed (HTTP ${response.status}).`;
      try {
        const errData = await response.json();
        if (errData.error) errMessage = errData.error;
      } catch {
        // Keep fallback message
      }
      botMsg.setError(errMessage);
      checkHealth();
      return;
    }

    const reader = response.body.getReader();
    const decoder = new TextDecoder("utf-8");
    let buffer = "";

    while (true) {
      const { value, done } = await reader.read();
      if (done) break;

      buffer += decoder.decode(value, { stream: true });
      const lines = buffer.split("\n");
      buffer = lines.pop(); // Keep incomplete trailing line for next chunk

      for (const line of lines) {
        if (!line.trim()) continue;
        const payload = JSON.parse(line);
        if (payload.error) {
          botMsg.setError(payload.error);
          return;
        }
        if (payload.token) {
          receivedAnyToken = true;
          fullReply += payload.token;
          botMsg.setText(fullReply, true);
        }
      }
    }

    // Flush any remaining buffered line
    if (buffer.trim()) {
      const payload = JSON.parse(buffer);
      if (payload.token) {
        receivedAnyToken = true;
        fullReply += payload.token;
      }
    }

    if (receivedAnyToken) {
      botMsg.setText(fullReply, false);
      botMsg.finish();
      if (requestVersion === clearVersion) {
        chatHistory.push({ role: "user", content: message });
        chatHistory.push({ role: "assistant", content: fullReply });
        if (chatHistory.length > MAX_HISTORY_MESSAGES) {
          chatHistory = chatHistory.slice(-MAX_HISTORY_MESSAGES);
        }
      }
    } else {
      botMsg.setError("PriNova returned an empty response. Please try again.");
    }
  } catch (err) {
    if (err.name === "AbortError") {
      if (receivedAnyToken) {
        botMsg.setText(fullReply, false);
        botMsg.finish();
        if (requestVersion === clearVersion) {
          chatHistory.push({ role: "user", content: message });
          chatHistory.push({ role: "assistant", content: fullReply });
          if (chatHistory.length > MAX_HISTORY_MESSAGES) {
            chatHistory = chatHistory.slice(-MAX_HISTORY_MESSAGES);
          }
        }
      } else {
        botMsg.setError("Generation stopped.");
      }
    } else {
      botMsg.setError(
        "Could not connect to PriNova's server. Please try again in a moment."
      );
      checkHealth();
    }
  } finally {
    isStreaming = false;
    activeController = null;
    updateSendButtonState();
    messageInput.focus();
  }
}

// --- Clear chat ---
function clearChat() {
  clearVersion++;
  if (activeController) {
    activeController.abort();
  }

  const rows = chatMessages.querySelectorAll(".message-row");
  rows.forEach((row) => row.remove());
  chatHistory = [];

  if (welcomeScreen) {
    welcomeScreen.style.display = "flex";
  }

  messageInput.value = "";
  autoResizeInput();
  messageInput.focus();
}

// --- Event Listeners ---
chatForm.addEventListener("submit", (event) => {
  event.preventDefault();
  if (isStreaming && activeController) {
    activeController.abort();
    return;
  }
  sendMessage();
});

messageInput.addEventListener("input", autoResizeInput);

messageInput.addEventListener("keydown", (event) => {
  if (event.key === "Enter" && !event.shiftKey) {
    event.preventDefault();
    if (!isStreaming && messageInput.value.trim()) {
      sendMessage();
    }
  }
});

clearBtn.addEventListener("click", clearChat);

document.querySelectorAll(".starter-card").forEach((card) => {
  card.addEventListener("click", () => {
    const prompt = card.getAttribute("data-prompt");
    if (prompt) sendMessage(prompt);
  });
});

// Start initial health check and refresh periodically
checkHealth();
setInterval(checkHealth, 15000);
updateSendButtonState();
messageInput.focus();

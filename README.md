# PriNova Web

**Founded by LADI PRITAM KUMAR**

This is the web version of **PriNova**, safely separated inside `prinova-web/` so your original Java Swing files (`Main.java`, `OllamaClient.java`, `Chatbot.java`) remain untouched.

It runs in **two modes automatically**:
- **Local Mode (on your PC):** Uses **Ollama** (`qwen2.5:1.5b`) when `GEMINI_API_KEY` is not set.
- **Public Cloud Mode (on Render.com):** Uses **Google Gemini API** when `GEMINI_API_KEY` is set.

---

## Folder Structure

```text
prinova-web/
├── src/
│   ├── OllamaService.java   # Connects to Ollama (local) or Gemini API (cloud)
│   └── PriNovaServer.java   # Built-in Java web server + rate limiting
├── public/
│   ├── index.html           # Web page structure
│   ├── style.css            # Modern dark theme styling
│   └── app.js               # Streaming chat, Markdown & Copy buttons
├── Dockerfile               # Tells Render.com how to build and run PriNova
├── render.yaml              # Render deployment blueprint
├── .gitignore               # Protects secrets & ignores compiled files
├── .dockerignore            # Keeps Docker image clean
├── start.bat                # One-click local launcher for Windows
└── README.md                # This guide
```

---

## Run Locally (on your PC)

1. Make sure **Ollama** is running on your computer.
2. Double-click **`start.bat`** inside `prinova-web/`.
3. Open **`http://localhost:8080`**.

---

## Deploy Online 24/7 (Free via Render.com + Gemini API)

### Step 1: Get a free Google Gemini API key
1. Go to **https://aistudio.google.com/apikey** and sign in with Google.
2. Click **Create API key** and copy it somewhere safe.
3. **Never paste your API key into your code or GitHub!**

### Step 2: Put `prinova-web` on GitHub
1. Create a free account at **https://github.com** if you don't have one.
2. Create a new repository (for example, `prinova-web`).
3. Upload all files from inside `prinova-web/` *(skip `out/`)* — or run in PowerShell inside `prinova-web`:
   ```powershell
   git init
   git add .
   git commit -m "Initial PriNova web app"
   git branch -M main
   git remote add origin https://github.com/<YOUR-USERNAME>/prinova-web.git
   git push -u origin main
   ```

### Step 3: Deploy on Render.com
1. Go to **https://render.com** and sign in with your GitHub account.
2. Click **New +** → **Web Service** → select your `prinova-web` repository.
3. Render detects **`Dockerfile`** automatically:
   - **Runtime:** Docker
   - **Instance Type:** Free
4. Under **Environment Variables**, add:
   - `AI_PROVIDER` = `gemini`
   - `GEMINI_MODEL` = `gemini-3.5-flash-lite`
   - `GEMINI_API_KEY` = *(paste your secret key from Step 1)*
5. Click **Create Web Service** and wait 2–3 minutes for the build.
6. Render will give you a live public link like:
   **`https://prinova-ai-chatbot.onrender.com`**

Anyone in the world can now open PriNova 24/7 — even when your PC is turned off!

> **Good to know:** On Render's free plan, the server sleeps after ~15 minutes of no visitors, so the very first visit after sleeping takes ~30–50 seconds to wake up. Built-in rate limiting (20 messages/minute per IP) helps protect your free Gemini API quota.

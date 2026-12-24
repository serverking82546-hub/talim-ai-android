# Supabase Setup for Talim AI

1. Create a free project at [supabase.com](https://supabase.com/dashboard).
2. Open **SQL Editor → New Query**.
3. Copy and paste [`schema.sql`](./schema.sql) and click **Run**.
4. In **Project Settings → API**, copy:
   - **Project URL** (e.g. `https://xxxx.supabase.co`)
   - **Anon / Publishable Key** (`eyJ...` or `sb_publishable_...`)
   > Never put your `service_role` key inside an Android APK!
5. In the **Talim AI APK**, open **Profile → API & Supabase Keys Vault**, set your Vault password, and paste your Project URL, Anon Key, and Gemini API Key (from [Google AI Studio](https://aistudio.google.com/apikey)).
6. Keys are encrypted locally using Android Keystore (`AES-256-GCM`) and never committed to GitHub.
7. Optionally, add `SUPABASE_URL` and `SUPABASE_ANON_KEY` in **GitHub → Settings → Secrets and variables → Actions** if you want the GitHub Actions workflow to pre-populate non-secret Supabase defaults in `BuildConfig` (keep `GEMINI_API_KEY` user-entered in the app Vault for safety, or inject only into a private repo).

## Tables Created
| Table | Purpose |
|---|---|
| `talim_profiles` | Display name, location, bio, glass theme, preferred Gemini model, voice gender |
| `talim_memories` | Saved AI memory facts synced across devices |
| `talim_history` | Voice/chat/orb/agent command history |
| `talim_messages` | Full chat conversation thread with model & latency metadata |
| `talim_agent_logs` | Step-by-step screen control agent execution log |

All tables have **Row Level Security (RLS)** enabled so each logged-in user can only read/write their own rows.

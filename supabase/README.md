# Supabase + Google (Gmail) Sign-In Setup for Talim AI

1. Create a free project at [supabase.com](https://supabase.com/dashboard).
2. Open **SQL Editor → New Query**, paste [`schema.sql`](./schema.sql), and click **Run** (safe to re-run on existing projects).
3. In **Project Settings → API**, copy **Project URL** and **Anon / Publishable Key** into the app's **Profile → API & Supabase Keys Vault**. *(Never put `service_role` in the APK.)*

## Enable One-Time Google / Gmail Login
1. In [Google Cloud Console → APIs & Services → Credentials](https://console.cloud.google.com/apis/credentials), create an **OAuth Client ID (Web application)** and add this **Authorized redirect URI**:
   ```
   https://<YOUR-PROJECT-REF>.supabase.co/auth/v1/callback
   ```
2. In **Supabase Dashboard → Authentication → Providers → Google**:
   - Turn **Enable Google** ON and paste your Google **Client ID** and **Client Secret**.
3. In **Supabase Dashboard → Authentication → URL Configuration → Redirect URLs**, add:
   ```
   com.talim.ai://auth/callback
   ```
4. Now tap **Continue with Google (Gmail)** inside the Talim AI APK! Sessions persist across restarts via Android Keystore encryption + automatic token refresh, and all chat history, voice logs, memories, and preferences restore automatically when signing back in with the same Gmail.

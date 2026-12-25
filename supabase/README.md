# Supabase Email and Google Account Setup for Talim AI

1. Create a free project at [supabase.com](https://supabase.com/dashboard).
2. Open **SQL Editor → New Query**, paste [`schema.sql`](./schema.sql), and click **Run** (safe to re-run on existing projects).
3. Configure the **Project URL** and **Anon / Publishable Key** using either:
   - In the app: **Profile → Supabase Account → Sign Up / Sign In → Supabase project setup**.
   - At build time: `SUPABASE_URL` and `SUPABASE_ANON_KEY` in `local.properties` or GitHub Actions **Variables**.
   Use only the public anon/publishable key. **Never put `service_role` or a secret key in the APK.**

## Enable Google OAuth
1. In [Google Cloud Console → APIs & Services → Credentials](https://console.cloud.google.com/apis/credentials), create an **OAuth Client ID (Web application)** and add this **Authorized redirect URI**:
   ```
   https://<YOUR-PROJECT-REF>.supabase.co/auth/v1/callback
   ```
2. In **Supabase Dashboard → Authentication → Providers → Google**:
   - Turn **Enable Google** ON and paste your Google **Client ID** and **Client Secret**.
3. In **Supabase Dashboard → Authentication → URL Configuration → Redirect URLs**, allow:
   ```
   com.talim.ai://auth/callback
   ```
4. For email sign-up confirmations, ensure the email template redirects to the configured `redirect_to` URL (the app uses the same callback URI).
5. Tap **Continue with Google (Supabase account)** on the app's optional Sign Up / Sign In screen. This is separate from Google Drive backup sign-in.

Supabase Auth sessions persist across restarts using Android Keystore encryption and refresh tokens. Account authentication does not currently sync the app's local chat history or memories; Google Drive backup remains a separate opt-in feature.

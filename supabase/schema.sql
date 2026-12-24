-- ============================================================================
-- TALIM AI — SUPABASE DATABASE SCHEMA (PostgreSQL + Row Level Security)
-- Paste & run this entire file in Supabase Dashboard → SQL Editor → New Query
-- ============================================================================

create extension if not exists "pgcrypto";

-- 1. User Profiles (auto-synced with auth.users)
create table if not exists public.talim_profiles (
  id uuid primary key references auth.users(id) on delete cascade,
  display_name text not null default 'Taleem',
  location text not null default 'India',
  bio text default 'Helpful, smart and friendly personal AI.',
  theme text not null default 'crimson',
  preferred_model text not null default 'gemini-3.5-flash-lite',
  voice_gender text not null default 'male' check (voice_gender in ('male', 'female')),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

-- 2. AI Memory Store
create table if not exists public.talim_memories (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  content text not null,
  created_at timestamptz not null default now()
);
create index if not exists idx_talim_memories_user_created
  on public.talim_memories(user_id, created_at desc);

-- 3. Command & Prompt History
create table if not exists public.talim_history (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  prompt text not null,
  source text not null default 'app' check (source in ('app', 'voice', 'orb', 'agent')),
  created_at timestamptz not null default now()
);
create index if not exists idx_talim_history_user_created
  on public.talim_history(user_id, created_at desc);

-- 4. Full Chat Messages (multi-device synced thread)
create table if not exists public.talim_messages (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  role text not null check (role in ('user', 'ai')),
  content text not null,
  model_used text,
  latency_ms integer,
  created_at timestamptz not null default now()
);
create index if not exists idx_talim_messages_user_created
  on public.talim_messages(user_id, created_at asc);

-- 5. Screen Control Agent Logs (optional audit trail for automation tasks)
create table if not exists public.talim_agent_logs (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  goal text not null,
  step_number integer not null default 1,
  action text not null,
  thought text,
  target_package text,
  status text not null default 'ok',
  created_at timestamptz not null default now()
);
create index if not exists idx_talim_agent_logs_user_created
  on public.talim_agent_logs(user_id, created_at desc);

-- Updated_at trigger for talim_profiles
create or replace function public.handle_talim_updated_at()
returns trigger
language plpgsql
as $$
begin
  new.updated_at = now();
  return new;
end;
$$;

drop trigger if exists trg_talim_profiles_updated_at on public.talim_profiles;
create trigger trg_talim_profiles_updated_at
  before update on public.talim_profiles
  for each row execute function public.handle_talim_updated_at();

-- Auto-create talim_profiles row when a new user signs up
create or replace function public.handle_new_talim_user()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
begin
  insert into public.talim_profiles (id, display_name)
  values (
    new.id,
    coalesce(new.raw_user_meta_data ->> 'name', split_part(new.email, '@', 1), 'Taleem')
  )
  on conflict (id) do nothing;
  return new;
end;
$$;

drop trigger if exists on_auth_user_created_talim on auth.users;
create trigger on_auth_user_created_talim
  after insert on auth.users
  for each row execute function public.handle_new_talim_user();

-- ============================================================================
-- ROW LEVEL SECURITY (Users can ONLY access their own rows)
-- ============================================================================
alter table public.talim_profiles enable row level security;
alter table public.talim_memories enable row level security;
alter table public.talim_history enable row level security;
alter table public.talim_messages enable row level security;
alter table public.talim_agent_logs enable row level security;

-- Profiles policies
drop policy if exists "Users read own profile" on public.talim_profiles;
create policy "Users read own profile" on public.talim_profiles
  for select using (auth.uid() = id);
drop policy if exists "Users insert own profile" on public.talim_profiles;
create policy "Users insert own profile" on public.talim_profiles
  for insert with check (auth.uid() = id);
drop policy if exists "Users update own profile" on public.talim_profiles;
create policy "Users update own profile" on public.talim_profiles
  for update using (auth.uid() = id) with check (auth.uid() = id);

-- Memories policies
drop policy if exists "Users read own memories" on public.talim_memories;
create policy "Users read own memories" on public.talim_memories
  for select using (auth.uid() = user_id);
drop policy if exists "Users insert own memories" on public.talim_memories;
create policy "Users insert own memories" on public.talim_memories
  for insert with check (auth.uid() = user_id);
drop policy if exists "Users delete own memories" on public.talim_memories;
create policy "Users delete own memories" on public.talim_memories
  for delete using (auth.uid() = user_id);

-- History policies
drop policy if exists "Users read own history" on public.talim_history;
create policy "Users read own history" on public.talim_history
  for select using (auth.uid() = user_id);
drop policy if exists "Users insert own history" on public.talim_history;
create policy "Users insert own history" on public.talim_history
  for insert with check (auth.uid() = user_id);
drop policy if exists "Users delete own history" on public.talim_history;
create policy "Users delete own history" on public.talim_history
  for delete using (auth.uid() = user_id);

-- Messages policies
drop policy if exists "Users read own messages" on public.talim_messages;
create policy "Users read own messages" on public.talim_messages
  for select using (auth.uid() = user_id);
drop policy if exists "Users insert own messages" on public.talim_messages;
create policy "Users insert own messages" on public.talim_messages
  for insert with check (auth.uid() = user_id);
drop policy if exists "Users delete own messages" on public.talim_messages;
create policy "Users delete own messages" on public.talim_messages
  for delete using (auth.uid() = user_id);

-- Agent logs policies
drop policy if exists "Users read own agent logs" on public.talim_agent_logs;
create policy "Users read own agent logs" on public.talim_agent_logs
  for select using (auth.uid() = user_id);
drop policy if exists "Users insert own agent logs" on public.talim_agent_logs;
create policy "Users insert own agent logs" on public.talim_agent_logs
  for insert with check (auth.uid() = user_id);
drop policy if exists "Users delete own agent logs" on public.talim_agent_logs;
create policy "Users delete own agent logs" on public.talim_agent_logs
  for delete using (auth.uid() = user_id);

-- Enable Realtime (optional, safe to ignore if already added)
do $$
begin
  alter publication supabase_realtime add table public.talim_memories;
exception when duplicate_object then null;
end $$;
do $$
begin
  alter publication supabase_realtime add table public.talim_messages;
exception when duplicate_object then null;
end $$;

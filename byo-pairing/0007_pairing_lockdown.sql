-- 0007_pairing_lockdown.sql
-- Run once in the Supabase SQL editor (BYO Player project). Safe to re-run.
--
-- Before this, byo.pairing_sessions and byo.remote_input could be read by anyone holding the
-- publishable key: both had a "using (true)" select policy, a select grant to anon, and were in
-- the Realtime publication. pairing_sessions.payload carried each new TV's device secret and the
-- provider login typed on the phone, and remote_input carried whatever the phone typed after that.
--
-- After this, neither table can be read from outside. The TV already learns everything it needs
-- through RPCs that check the pairing token or the device secret (byo_pair_status, byo_pair_claim,
-- byo_remote_poll), so nothing in the app depends on reading the tables. Older app versions keep
-- pairing, because they have always polled byo_pair_status every 3 seconds next to Realtime.

-- 1. Nobody outside reads the rows.
drop policy if exists ps_read on byo.pairing_sessions;
drop policy if exists ri_read on byo.remote_input;
revoke select on byo.pairing_sessions from anon, authenticated;
revoke select on byo.remote_input from anon, authenticated;

-- 2. Nothing is broadcast over Realtime.
do $$ begin
  alter publication supabase_realtime drop table byo.remote_input;
exception when others then null; end $$;
do $$ begin
  alter publication supabase_realtime drop table byo.pairing_sessions;
exception when others then null; end $$;

-- 3. The claim hands the payload to the TV once and then forgets it, so the device secret and the
--    provider login do not sit in the table afterwards.
create or replace function byo.pair_claim(p_token text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare s byo.pairing_sessions%rowtype;
begin
  select * into s from byo.pairing_sessions where token_hash = byo._hash(p_token) for update;
  if not found then return jsonb_build_object('error','not_found'); end if;
  if s.status <> 'paired' then return jsonb_build_object('status', s.status); end if;
  -- single use: the token stops working and the stored copy of the payload is wiped
  update byo.pairing_sessions set token_hash = 'claimed:'||s.id::text, payload = '{}'::jsonb where id = s.id;
  return jsonb_build_object('ok', true, 'payload', s.payload, 'status','paired');
end $$;
revoke all on function byo.pair_claim(text) from public;
grant execute on function byo.pair_claim(text) to anon, authenticated;

-- 4. Phone input waits a few minutes at most. A TV that is switched off never collects it, and
--    typed provider passwords should not wait around for it.
create or replace function byo.remote_send(p_device_id uuid, p_secret text, p_kind text, p_value text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare ok boolean;
begin
  select (device_secret = byo._hash(p_secret)) or (phone_token is not null and phone_token = p_secret)
    into ok from byo.devices where id = p_device_id and status <> 'removed';
  if not coalesce(ok,false) then return jsonb_build_object('error','unauthorised'); end if;
  if not byo._rl('remote:'||p_device_id::text, 60, 60) then return jsonb_build_object('error','rate_limited'); end if;
  delete from byo.remote_input where created_at < now() - interval '5 minutes';
  insert into byo.remote_input(device_id, kind, value) values (p_device_id, coalesce(p_kind,'text'), coalesce(p_value,''));
  -- keep only the last 50 per device
  delete from byo.remote_input where device_id = p_device_id and id not in (
    select id from byo.remote_input where device_id = p_device_id order by created_at desc limit 50);
  return jsonb_build_object('ok', true);
end $$;
revoke all on function byo.remote_send(uuid,text,text,text) from public;
grant execute on function byo.remote_send(uuid,text,text,text) to anon, authenticated;

-- 5. Clean out what is already stored.
update byo.pairing_sessions set payload = '{}'::jsonb
 where payload is distinct from '{}'::jsonb
   and (token_hash like 'claimed:%' or expires_at < now() - interval '1 hour');
delete from byo.remote_input where created_at < now() - interval '5 minutes';

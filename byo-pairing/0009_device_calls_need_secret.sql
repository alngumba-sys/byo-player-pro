-- 0009_device_calls_need_secret.sql
-- Run once in the Supabase SQL editor (BYO Player project), after 0008. Safe to re-run.
--
-- Listing the TVs on an account, renaming one, signing one out and removing one asked for nothing
-- but the account id. An account id is not a secret, so anyone who learned one could list that
-- account's TVs and unlink them.
--
-- These calls now come from a paired TV, which proves itself with the secret it was given when it
-- was paired (the same one it already sends with its heartbeat):
--   list     : any TV on the account can list the account's TVs
--   rename, sign out, remove : a TV can only change itself
--
-- The old versions without the secret are removed. A TV still on an app older than 3.37.86 keeps
-- working; only its "Your devices" list stays empty and a rename is not saved to the account until
-- the app updates.

drop function if exists public.byo_device_list(uuid);
drop function if exists public.byo_device_rename(uuid, uuid, text);
drop function if exists public.byo_device_signout(uuid, uuid);
drop function if exists public.byo_device_remove(uuid, uuid);
drop function if exists byo.device_list(uuid);
drop function if exists byo.device_rename(uuid, uuid, text);
drop function if exists byo.device_signout(uuid, uuid);
drop function if exists byo.device_remove(uuid, uuid);

-- Is this a live TV on this account, holding the right secret?
create or replace function byo._auth_account_device(p_device_id uuid, p_user_id uuid, p_secret text) returns boolean
language sql stable security definer set search_path = byo, public, extensions as $$
  select p_user_id is not null and coalesce(p_secret, '') <> '' and exists(
    select 1 from byo.devices where id = p_device_id and user_id = p_user_id and device_secret = byo._hash(p_secret) and status <> 'removed');
$$;
revoke all on function byo._auth_account_device(uuid, uuid, text) from public, anon, authenticated;

create or replace function public.byo_device_list(p_user_id uuid, p_device_id uuid, p_secret text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
begin
  if not byo._auth_account_device(p_device_id, p_user_id, p_secret) then return '[]'::jsonb; end if;
  return coalesce((select jsonb_agg(jsonb_build_object('id',id,'deviceName',device_name,'platform',platform,
    'model',model,'appVersion',app_version,'profileName',profile_name,'status',status,
    'createdAt',created_at,'lastActiveAt',last_active_at) order by last_active_at desc)
    from byo.devices where user_id = p_user_id and status <> 'removed'), '[]'::jsonb);
end $$;
revoke all on function public.byo_device_list(uuid, uuid, text) from public;
grant execute on function public.byo_device_list(uuid, uuid, text) to anon, authenticated;

create or replace function public.byo_device_rename(p_device_id uuid, p_user_id uuid, p_name text, p_secret text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
begin
  if not byo._auth_account_device(p_device_id, p_user_id, p_secret) then return jsonb_build_object('ok', false); end if;
  update byo.devices set device_name = left(coalesce(nullif(trim(p_name), ''), device_name), 60) where id = p_device_id;
  return jsonb_build_object('ok', true);
end $$;
revoke all on function public.byo_device_rename(uuid, uuid, text, text) from public;
grant execute on function public.byo_device_rename(uuid, uuid, text, text) to anon, authenticated;

create or replace function public.byo_device_signout(p_device_id uuid, p_user_id uuid, p_secret text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
begin
  if not byo._auth_account_device(p_device_id, p_user_id, p_secret) then return jsonb_build_object('ok', false); end if;
  update byo.devices set status = 'signedout' where id = p_device_id;
  return jsonb_build_object('ok', true);
end $$;
revoke all on function public.byo_device_signout(uuid, uuid, text) from public;
grant execute on function public.byo_device_signout(uuid, uuid, text) to anon, authenticated;

create or replace function public.byo_device_remove(p_device_id uuid, p_user_id uuid, p_secret text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
begin
  if not byo._auth_account_device(p_device_id, p_user_id, p_secret) then return jsonb_build_object('ok', false); end if;
  update byo.devices set status = 'removed' where id = p_device_id;
  return jsonb_build_object('ok', true);
end $$;
revoke all on function public.byo_device_remove(uuid, uuid, text) from public;
grant execute on function public.byo_device_remove(uuid, uuid, text) to anon, authenticated;

notify pgrst, 'reload schema';

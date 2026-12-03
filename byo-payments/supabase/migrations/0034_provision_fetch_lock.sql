-- ============================================================================
-- 0034: a device's assigned connection goes to one device only.
--
-- byo_provision_fetch handed the pool login (server, username, password) to anyone who knew the
-- device key, up to 10 times over 3 days. A device key is not a secret: it is shown on screen and
-- read out to salespeople.
--
-- Now the first app to collect the connection sends a random value it made up and keeps. The
-- server remembers its hash, and from then on only a caller with the same value can collect that
-- connection again (the app does retry when the first load fails). Anyone else gets "none".
-- Apps on the previous version send no value: they keep working, but get 3 tries within one day
-- instead of 10 within three.
--
-- Builds on 0019 and 0030. Safe to run more than once. Run in the Supabase SQL Editor for BYO Tv.
-- ============================================================================

alter table byo.provisions add column if not exists fetch_hash text;

drop function if exists public.byo_provision_fetch(text);
create or replace function public.byo_provision_fetch(p_device_key text, p_nonce text default null)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare pv byo.provisions; c byo.conn_pool; v_hash text;
begin
    if not byo._rl('provfetch:' || left(coalesce(current_setting('request.headers', true)::jsonb->>'x-forwarded-for', 'anon'), 80), 60, 3600) then
        return jsonb_build_object('ok', true, 'none', true); end if;
    select * into pv from byo.provisions
     where device_key = p_device_key and acked_at is null and attempts < 10 and activated_at > now() - interval '3 days' for update;
    if not found then return jsonb_build_object('ok', true, 'none', true); end if;
    v_hash := case when coalesce(p_nonce, '') <> '' then encode(digest(p_nonce, 'sha256'), 'hex') end;
    if pv.fetch_hash is not null then
        -- already collected by a device that proved itself: only that device may ask again
        if v_hash is null or v_hash <> pv.fetch_hash then return jsonb_build_object('ok', true, 'none', true); end if;
    elsif v_hash is null then
        -- an app on the previous version: a short allowance, then closed
        if pv.attempts >= 3 or pv.activated_at < now() - interval '1 day' then return jsonb_build_object('ok', true, 'none', true); end if;
    elsif pv.attempts > 0 then
        -- collected before without a value, and now someone arrives with one: not provably the same device
        return jsonb_build_object('ok', true, 'none', true);
    end if;
    select * into c from byo.conn_pool where id = pv.pool_id;
    if not found then return jsonb_build_object('ok', true, 'none', true); end if;
    update byo.provisions set fetched_at = now(), attempts = attempts + 1, fetch_hash = coalesce(fetch_hash, v_hash) where device_key = p_device_key;
    return jsonb_build_object('ok', true, 'conn', jsonb_build_object('mode', c.mode, 'name', coalesce(nullif(c.name,''), 'BYO Player'), 'server', coalesce(c.server,''), 'url', coalesce(c.url,''),
                              'user', coalesce(c.username,''), 'pass', coalesce(c.password,''), 'epg', coalesce(c.epg,'')));
end $$;
revoke all on function public.byo_provision_fetch(text, text) from public;
grant execute on function public.byo_provision_fetch(text, text) to anon, authenticated;

notify pgrst, 'reload schema';

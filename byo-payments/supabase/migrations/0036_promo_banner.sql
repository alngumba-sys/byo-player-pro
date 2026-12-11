-- 0036_promo_banner.sql
-- Promo banner: the advert strip the TV app shows during playback.
--   * settings live in byo.app_config under the key 'promo_banner'
--   * the TV app reads them with public.byo_promo_config() (texts and timing only, nothing private)
--   * the support console reads and saves them with the admin actions fleet.promo_get and fleet.promo_set
-- Safe to run more than once.

create schema if not exists byo;
create table if not exists byo.app_config (key text primary key, value jsonb not null);
alter table byo.app_config enable row level security;

insert into byo.app_config(key, value) values ('promo_banner', jsonb_build_object(
    'enabled', true,
    'every_min', 20,
    'show_sec', 12,
    'first_min', 5,
    'audience', 'all',
    'headline', 'All your TV in one app.',
    'line', 'Live channels, movies and series on your TV. Call us to get set up.',
    'label', 'CALL OR WHATSAPP',
    'phone', '0712 207 911',
    'email', 'info@byoplayer.com'))
on conflict (key) do nothing;

-- ---------------------------------------------------------------- what the TV app reads
create or replace function public.byo_promo_config()
returns jsonb language sql stable security definer set search_path = byo, public as $$
    select coalesce((select value from byo.app_config where key = 'promo_banner'), '{}'::jsonb);
$$;
revoke all on function public.byo_promo_config() from public;
grant execute on function public.byo_promo_config() to anon, authenticated, service_role;

-- ---------------------------------------------------------------- console: one more layer on top of the admin function
-- The admin function that exists today is kept exactly as it is, moved aside once under the name
-- byo._admin_pre_promo. The new top layer answers the two promo actions and hands everything else to it.
-- NOTE for later updates: a migration that replaces public.byo_support_admin again must keep the two
-- promo actions below (or call this layer), otherwise the console's Promo banner panel stops working.
do $$
begin
    if to_regprocedure('byo._admin_pre_promo(text,jsonb)') is null then
        alter function public.byo_support_admin(text, jsonb) set schema byo;
        alter function byo.byo_support_admin(text, jsonb) rename to _admin_pre_promo;
    end if;
end $$;
revoke all on function byo._admin_pre_promo(text, jsonb) from public, anon, authenticated;

create or replace function public.byo_support_admin(p_action text, p_args jsonb default '{}'::jsonb)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare a jsonb := coalesce(p_args, '{}'::jsonb); v jsonb; cur jsonb;
begin
    if p_action = 'fleet.promo_get' then
        return jsonb_build_object('ok', true, 'promo', public.byo_promo_config());
    end if;
    if p_action = 'fleet.promo_set' then
        if nullif(trim(coalesce(a->>'headline', '')), '') is null then
            return jsonb_build_object('ok', false, 'error', 'Write a headline first.');
        end if;
        cur := public.byo_promo_config();
        v := jsonb_build_object(
            'enabled',   coalesce((a->>'enabled')::boolean, true),
            'every_min', least(720, greatest(1, coalesce(nullif(a->>'every_min', '')::int, 20))),
            'show_sec',  least(120, greatest(5, coalesce(nullif(a->>'show_sec', '')::int, 12))),
            'first_min', least(720, greatest(0, coalesce(nullif(a->>'first_min', '')::int, 0))),
            'audience',  case when a->>'audience' = 'trial' then 'trial' else 'all' end,
            'headline',  left(trim(a->>'headline'), 60),
            'line',      left(trim(coalesce(a->>'line', '')), 110),
            'label',     left(trim(coalesce(a->>'label', '')), 30),
            'phone',     left(trim(coalesce(a->>'phone', '')), 30),
            'email',     left(trim(coalesce(a->>'email', '')), 60),
            'updated_by', left(coalesce(nullif(trim(a->>'agent'), ''), 'support'), 60),
            'updated_at', to_char(now() at time zone 'utc', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'));
        insert into byo.app_config(key, value) values ('promo_banner', v)
            on conflict (key) do update set value = excluded.value;
        return jsonb_build_object('ok', true, 'promo', v);
    end if;
    return byo._admin_pre_promo(p_action, p_args);
end $$;
revoke all on function public.byo_support_admin(text, jsonb) from public, anon, authenticated;
grant execute on function public.byo_support_admin(text, jsonb) to service_role;

notify pgrst, 'reload schema';

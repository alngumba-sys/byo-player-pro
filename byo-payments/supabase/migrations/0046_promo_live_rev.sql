-- 0046_promo_live_rev.sql
-- When the promo banner is saved, every TV should pick up the new look on its next
-- flag poll (~20 s) without a restart. byo_device_flags / byo_device_checkin now
-- include promo_rev (the promo_banner updated_at stamp). The app fetches fresh
-- settings when that stamp changes.
-- Replaces only the two top wrappers (same shape as 0025). Safe to run more than once.

create or replace function public.byo_device_checkin(p_device_key text, p_state jsonb default '{}'::jsonb)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare r jsonb; v_req boolean; v_rev text;
begin   -- prov-wrapper + promo_rev
    r := coalesce(byo._device_checkin_base(p_device_key, p_state), '{}'::jsonb);
    v_req := byo._ref_required(p_device_key);
    r := r || jsonb_build_object('provision', exists(select 1 from byo.provisions where device_key = p_device_key and acked_at is null and attempts < 10 and activated_at > now() - interval '3 days'),
                                 'ref_required', v_req);
    r := r || jsonb_build_object('referred', case when v_req then exists(select 1 from byo.referrals where device_key = p_device_key) else true end);
    select coalesce(value->>'updated_at', '') into v_rev from byo.app_config where key = 'promo_banner';
    if coalesce(v_rev, '') <> '' then r := r || jsonb_build_object('promo_rev', v_rev); end if;
    return r;
end $$;
revoke all on function public.byo_device_checkin(text,jsonb) from public;
grant execute on function public.byo_device_checkin(text,jsonb) to anon, authenticated;

create or replace function public.byo_device_flags(p_device_key text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare r jsonb; v_req boolean; v_rev text;
begin   -- prov-wrapper + promo_rev
    r := coalesce(byo._device_flags_base(p_device_key), '{}'::jsonb);
    v_req := byo._ref_required(p_device_key);
    r := r || jsonb_build_object('provision', exists(select 1 from byo.provisions where device_key = p_device_key and acked_at is null and attempts < 10 and activated_at > now() - interval '3 days'),
                                 'ref_required', v_req);
    r := r || jsonb_build_object('referred', case when v_req then exists(select 1 from byo.referrals where device_key = p_device_key) else true end);
    select coalesce(value->>'updated_at', '') into v_rev from byo.app_config where key = 'promo_banner';
    if coalesce(v_rev, '') <> '' then r := r || jsonb_build_object('promo_rev', v_rev); end if;
    return r;
end $$;
revoke all on function public.byo_device_flags(text) from public;
grant execute on function public.byo_device_flags(text) to anon, authenticated;

notify pgrst, 'reload schema';

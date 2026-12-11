-- 0037_promo_banner_design.sql
-- Promo banner, second pass:
--   * the look (style, accent colour, corners, border, position, size) is saved with the rest of the settings
--   * fleet.promo_preview puts the banner on one TV within about 20 seconds, so the look can be checked
--     from the console without waiting for playback
-- Needs 0036_promo_banner.sql. Safe to run more than once.

create schema if not exists byo;

-- ---------------------------------------------------------------- console: promo actions on top of what 0036 left
create or replace function public.byo_support_admin(p_action text, p_args jsonb default '{}'::jsonb)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare a jsonb := coalesce(p_args, '{}'::jsonb); v jsonb; v_key text; v_hex text;
begin
    if p_action = 'fleet.promo_get' then
        return jsonb_build_object('ok', true, 'promo', public.byo_promo_config());
    end if;

    if p_action = 'fleet.promo_set' then
        if nullif(trim(coalesce(a->>'headline', '')), '') is null then
            return jsonb_build_object('ok', false, 'error', 'Write a headline first.');
        end if;
        v_hex := lower(trim(coalesce(a->>'accent', '')));
        if v_hex !~ '^#[0-9a-f]{6}$' then v_hex := '#ffb020'; end if;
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
            -- the look
            'style',     case when a->>'style' in ('amber','dark','light','outline') then a->>'style' else 'amber' end,
            'accent',    v_hex,
            'radius',    least(40, greatest(0, coalesce(nullif(a->>'radius', '')::int, 18))),
            'border',    least(6, greatest(0, coalesce(nullif(a->>'border', '')::int, 0))),
            'position',  case when a->>'position' = 'top' then 'top' else 'bottom' end,
            'size',      case when a->>'size' in ('s','m','l') then a->>'size' else 'm' end,
            'updated_by', left(coalesce(nullif(trim(a->>'agent'), ''), 'support'), 60),
            'updated_at', to_char(now() at time zone 'utc', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'));
        insert into byo.app_config(key, value) values ('promo_banner', v)
            on conflict (key) do update set value = excluded.value;
        return jsonb_build_object('ok', true, 'promo', v);
    end if;

    -- Show the banner on one TV now. The TV reads its flags every ~20 s, so it appears shortly after.
    if p_action = 'fleet.promo_preview' then
        v_key := nullif(trim(coalesce(a->>'device_key', a->>'tv_id', '')), '');
        if v_key is null then return jsonb_build_object('ok', false, 'error', 'Which TV? Enter its TV ID.'); end if;
        select t.device_key into v_key from byo.tv_devices t
         where t.device_key = v_key or upper(right(t.device_key, 6)) = upper(v_key)
         order by t.last_seen desc limit 1;
        if v_key is null then return jsonb_build_object('ok', false, 'error', 'No TV with that ID has checked in.'); end if;
        insert into byo.device_flags(device_key, flags) values (v_key, jsonb_build_object('promo_preview', extract(epoch from now())::bigint))
            on conflict (device_key) do update set flags = byo.device_flags.flags || jsonb_build_object('promo_preview', extract(epoch from now())::bigint);
        return jsonb_build_object('ok', true, 'tv', upper(right(v_key, 6)));
    end if;

    return byo._admin_pre_promo(p_action, p_args);
end $$;
revoke all on function public.byo_support_admin(text, jsonb) from public, anon, authenticated;
grant execute on function public.byo_support_admin(text, jsonb) to service_role;

notify pgrst, 'reload schema';

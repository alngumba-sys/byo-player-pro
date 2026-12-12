-- 0049_promo_text_colours.sql
-- Promo banner: each line of writing can have a colour of its own.
--   text_colours  "h:#ffffff;l:#eeeeee;p:#ffb020"
--     h headline, l line under it, u bullets, n phone label, p phone,
--     e email/website, f bottom extra line, b badge, q QR caption
-- A line with no colour here follows the words tone, as before. Line breaks typed into the
-- headline, the line under it, the email and the extra line are kept as typed.
-- Needs 0048. Safe to run more than once.

create schema if not exists byo;

create or replace function public.byo_support_admin(p_action text, p_args jsonb default '{}'::jsonb)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare a jsonb := coalesce(p_args, '{}'::jsonb); v jsonb; v_key text; v_hex text; v_sec text; v_bak text; v_txt text; v_hi jsonb; e text; v_sz text; v_sdc text; v_tc text;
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
        v_sec := lower(trim(coalesce(a->>'secondary', '')));
        if v_sec !~ '^#[0-9a-f]{6}$' then v_sec := ''; end if;
        v_bak := lower(trim(coalesce(a->>'backdrop', '')));
        if v_bak !~ '^#[0-9a-f]{6}$' then v_bak := ''; end if;
        v_txt := lower(trim(coalesce(a->>'text_colour', '')));
        if v_txt !~ '^#[0-9a-f]{6}$' then v_txt := ''; end if;
        v_sdc := lower(trim(coalesce(a->>'side_colour', '')));
        if v_sdc !~ '^#[0-9a-f]{6}$' then v_sdc := ''; end if;
        v_tc := lower(trim(coalesce(a->>'text_colours', '')));
        if v_tc !~ '^[a-z0-9:;#]*$' then v_tc := ''; end if;
        v_tc := left(v_tc, 200);
        v_sz := trim(coalesce(a->>'text_sizes', ''));
        if v_sz !~ '^[a-zA-Z0-9:;.]*$' then v_sz := ''; end if;
        v_sz := left(v_sz, 200);
        v_hi := '[]'::jsonb;
        if jsonb_typeof(a->'highlights') = 'array' then
            for e in select jsonb_array_elements_text(a->'highlights') loop
                if nullif(trim(e), '') is not null and jsonb_array_length(v_hi) < 4 then
                    v_hi := v_hi || to_jsonb(left(trim(e), 40));
                end if;
            end loop;
        end if;
        v := jsonb_build_object(
            'enabled',   coalesce((a->>'enabled')::boolean, true),
            'every_min', least(720, greatest(1, coalesce(nullif(a->>'every_min', '')::int, 20))),
            'show_sec',  least(120, greatest(5, coalesce(nullif(a->>'show_sec', '')::int, 12))),
            'first_min', least(720, greatest(0, coalesce(nullif(a->>'first_min', '')::int, 0))),
            'audience',  case when a->>'audience' in ('trial','expiring','active') then a->>'audience' else 'all' end,
            'max_per_day', least(50, greatest(0, coalesce(nullif(a->>'max_per_day', '')::int, 0))),
            'headline',  left(trim(a->>'headline'), 60),
            'line',      left(trim(coalesce(a->>'line', '')), 110),
            'label',     left(trim(coalesce(a->>'label', '')), 30),
            'phone',     left(trim(coalesce(a->>'phone', '')), 30),
            'email',     left(trim(coalesce(a->>'email', '')), 60),
            'style',     case when a->>'style' in ('amber','dark','light','outline') then a->>'style' else 'amber' end,
            'accent',    v_hex,
            'secondary', v_sec,
            'side_colour', v_sdc,
            'backdrop',  v_bak,
            'text_theme', case when a->>'text_theme' in ('light','dark') then a->>'text_theme' else 'auto' end,
            'text_colour', v_txt,
            'radius',    least(40, greatest(0, coalesce(nullif(a->>'radius', '')::int, 18)))
        ) || jsonb_build_object(
            'border',    least(6, greatest(0, coalesce(nullif(a->>'border', '')::int, 0))),
            'position',  case when a->>'position' = 'top' then 'top' else 'bottom' end,
            'size',      case when a->>'size' in ('s','m','l') then a->>'size' else 'm' end,
            'safe_margin', coalesce((a->>'safe_margin')::boolean, true),
            'layout_mode', case when a->>'layout_mode' = 'l_frame' then 'l_frame' else 'overlay' end,
            'logo_url',  left(trim(coalesce(a->>'logo_url', '')), 300),
            'highlights', v_hi,
            'footer_note', left(trim(coalesce(a->>'footer_note', '')), 60),
            'badge_text', left(trim(coalesce(a->>'badge_text', '')), 24),
            'badge_style', case when a->>'badge_style' in ('pill','ribbon','bordered') then a->>'badge_style' else 'none' end,
            'content_layout', case when a->>'content_layout' in ('two_col','headline') then a->>'content_layout' else 'bullets' end,
            'qr_enabled', coalesce((a->>'qr_enabled')::boolean, false),
            'qr_url',    left(trim(coalesce(a->>'qr_url', '')), 300),
            'qr_label',  left(trim(coalesce(nullif(a->>'qr_label', ''), 'Scan to download')), 30),
            'qr_position', case when a->>'qr_position' = 'left' then 'left' else 'right' end,
            'side_image', left(trim(coalesce(a->>'side_image', '')), 400),
            'bottom_image', left(trim(coalesce(a->>'bottom_image', '')), 400),
            'side_fill_image', left(trim(coalesce(a->>'side_fill_image', '')), 400),
            'bottom_fill_image', left(trim(coalesce(a->>'bottom_fill_image', '')), 400),
            'image_mode', case when a->>'image_mode' = 'only' then 'only' else 'background' end
        ) || jsonb_build_object(
            'image_fit', case when a->>'image_fit' = 'cover' then 'cover' else 'contain' end,
            'art_scrim', case when a->>'art_scrim' in ('light','medium','heavy') then a->>'art_scrim' else 'none' end,
            'art_pos',  case when a->>'art_pos' in ('top','bottom','left','right') then a->>'art_pos' else 'center' end,
            'art_zoom', least(600, greatest(40, coalesce(nullif(a->>'art_zoom', '')::int, 100))),
            'art_x',    least(150, greatest(-150, coalesce(nullif(a->>'art_x', '')::int, 0))),
            'art_y',    least(150, greatest(-150, coalesce(nullif(a->>'art_y', '')::int, 0))),
            'art_zoom2', least(600, greatest(40, coalesce(nullif(a->>'art_zoom2', '')::int, 100))),
            'art_x2',   least(150, greatest(-150, coalesce(nullif(a->>'art_x2', '')::int, 0))),
            'art_y2',   least(150, greatest(-150, coalesce(nullif(a->>'art_y2', '')::int, 0))),
            'text_x',   least(150, greatest(-150, coalesce(nullif(a->>'text_x', '')::int, 0))),
            'text_y',   least(150, greatest(-150, coalesce(nullif(a->>'text_y', '')::int, 0))),
            'text_x2',  least(150, greatest(-150, coalesce(nullif(a->>'text_x2', '')::int, 0))),
            'text_y2',  least(150, greatest(-150, coalesce(nullif(a->>'text_y2', '')::int, 0))),
            'text_pos', case when coalesce(a->>'text_pos', '') ~ '^[a-zA-Z0-9:,;-]*$'
                             then left(coalesce(a->>'text_pos', ''), 200) else '' end,
            'text_sizes', v_sz,
            'text_colours', v_tc,
            'side_fill',   case when a->>'side_fill' = 'picture' then 'picture' else 'colour' end,
            'bottom_fill', case when a->>'bottom_fill' = 'picture' then 'picture' else 'colour' end,
            'updated_by', left(coalesce(nullif(trim(a->>'agent'), ''), 'support'), 60),
            'updated_at', to_char(now() at time zone 'utc', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')
        );

        insert into byo.app_config(key, value) values ('promo_banner', v)
            on conflict (key) do update set value = excluded.value;
        return jsonb_build_object('ok', true, 'promo', v);
    end if;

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

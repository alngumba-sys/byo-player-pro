-- 0008_hotel_tv_keys.sql
-- Run once in the Supabase SQL editor (BYO Player project), after 0007. Safe to re-run.
--
-- Until now the hotel functions the TV calls needed nothing but a room code, and room codes are
-- easy to guess (savanna-demo-101). Anyone could:
--   * call byo_hotel_poll and take a guest's welcome, so the real TV got nothing and the caller
--     learned the guest's name;
--   * read the hotel's welcome settings, Wi-Fi password included;
--   * file fake guest requests for any room.
--
-- Now each room's TV holds its own key.
--   * byo_hotel_register_tv(hotel, hotel secret, room): the hotel issues (or replaces) a room key.
--   * byo_hotel_claim_tv(room): a TV in a room that has no key yet claims one for itself the first
--     time it runs this version, so TVs already on the wall secure themselves after the app update
--     with nobody typing a key on a remote.
--   * poll, get_config and request take the key. A room that has a key refuses callers without it.
--
-- Nothing stops working when this file is run: a room with no key yet behaves as before until its
-- TV claims one. When every TV has updated, close the door for good, per hotel:
--     update byo.hotels set require_tv_key = true, tv_claim_open = false where code = 'your-hotel';
--
-- Room codes are also normalised in one place now. Check-in already stripped spaces and hyphens
-- from the room ("A-12" became savanna-demo-a12) but the TV functions used the code as typed, so a
-- TV set to savanna-demo-A-12 never matched.

create table if not exists byo.hotel_tvs (
  room            text primary key,              -- normalised full room code, e.g. savanna-demo-a12
  tv_secret_hash  text not null,
  created_at      timestamptz not null default now()
);
alter table byo.hotel_tvs enable row level security;   -- no policies: only the functions below touch it

alter table byo.hotels add column if not exists require_tv_key boolean not null default false;
alter table byo.hotels add column if not exists tv_claim_open  boolean not null default true;

-- Which hotel does a typed room code belong to? The longest hotel code that the text starts with.
create or replace function byo._room_hotel(p_code text) returns text
language sql stable security definer set search_path = byo, public, extensions as $$
  select h.code from byo.hotels h
   where lower(trim(coalesce(p_code,''))) like h.code || '-%'
   order by length(h.code) desc limit 1
$$;

-- One way to write a room code, used by every hotel function: hotel code, a hyphen, then the room
-- with everything except letters and numbers removed.
create or replace function byo._room(p_code text) returns text
language sql stable security definer set search_path = byo, public, extensions as $$
  select case when byo._room_hotel(p_code) is null then lower(trim(coalesce(p_code,'')))
              else byo._room_hotel(p_code) || '-' ||
                   regexp_replace(substr(lower(trim(p_code)), length(byo._room_hotel(p_code)) + 2), '[^a-z0-9]+', '', 'g') end
$$;

-- May this caller act as the TV in this room?
create or replace function byo._hotel_tv_ok(p_room text, p_tv_key text) returns boolean
language plpgsql stable security definer set search_path = byo, public, extensions as $$
declare v_hash text; v_req boolean;
begin
  select tv_secret_hash into v_hash from byo.hotel_tvs where room = p_room;
  if v_hash is not null then
    return coalesce(p_tv_key, '') <> '' and v_hash = encode(digest(p_tv_key, 'sha256'), 'hex');
  end if;
  -- no key issued for this room yet: allowed only while the hotel has not made keys compulsory
  select require_tv_key into v_req from byo.hotels where code = byo._room_hotel(p_room);
  return not coalesce(v_req, false);
end $$;

revoke all on function byo._room_hotel(text) from public, anon, authenticated;
revoke all on function byo._room(text) from public, anon, authenticated;
revoke all on function byo._hotel_tv_ok(text, text) from public, anon, authenticated;

-- The hotel issues a key for a room, or replaces the one it had. Needs the hotel secret.
create or replace function public.byo_hotel_register_tv(p_hotel text, p_secret text, p_room text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare h byo.hotels; rc text; v_key text;
begin
  select * into h from byo.hotels where code = lower(trim(p_hotel));
  if h.code is null or h.secret <> p_secret then return jsonb_build_object('ok', false, 'error', 'not allowed'); end if;
  rc := h.code || '-' || regexp_replace(lower(trim(coalesce(p_room,''))), '[^a-z0-9]+', '', 'g');
  if rc = h.code || '-' then return jsonb_build_object('ok', false, 'error', 'room required'); end if;
  -- This key may have to be typed on a TV remote, so it is 12 characters from an alphabet without look-alikes
  -- (no 0/o, 1/l). That is still about 60 bits, far beyond guessing.
  select string_agg(substr('abcdefghjkmnpqrstuvwxyz23456789', (get_byte(b, i) % 31) + 1, 1), '') into v_key
    from (select gen_random_bytes(12) b) q, generate_series(0, 11) i;
  insert into byo.hotel_tvs(room, tv_secret_hash) values (rc, encode(digest(v_key, 'sha256'), 'hex'))
  on conflict (room) do update set tv_secret_hash = excluded.tv_secret_hash, created_at = now();
  return jsonb_build_object('ok', true, 'room', rc, 'tv_key', v_key);
end $$;
revoke all on function public.byo_hotel_register_tv(text, text, text) from public;
grant execute on function public.byo_hotel_register_tv(text, text, text) to anon, authenticated;

-- A TV in a room with no key yet takes one for itself. First come, first served, and only while the
-- hotel leaves this open. If the wrong device got there first, byo_hotel_register_tv replaces the key.
create or replace function public.byo_hotel_claim_tv(p_room text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare hc text; rc text; h byo.hotels; v_key text;
begin
  if not byo._rl('hclaim:' || left(coalesce(current_setting('request.headers', true)::jsonb->>'x-forwarded-for', 'anon'), 80), 120, 3600) then
    return jsonb_build_object('ok', false, 'error', 'slow down'); end if;
  hc := byo._room_hotel(p_room); rc := byo._room(p_room);
  if hc is null then return jsonb_build_object('ok', false, 'error', 'unknown room'); end if;
  select * into h from byo.hotels where code = hc;
  if exists (select 1 from byo.hotel_tvs where room = rc) then return jsonb_build_object('ok', false, 'error', 'claimed', 'room', rc); end if;
  if not h.tv_claim_open then return jsonb_build_object('ok', false, 'error', 'closed', 'room', rc); end if;
  v_key := encode(gen_random_bytes(16), 'hex');
  begin
    insert into byo.hotel_tvs(room, tv_secret_hash) values (rc, encode(digest(v_key, 'sha256'), 'hex'));
  exception when unique_violation then return jsonb_build_object('ok', false, 'error', 'claimed', 'room', rc); end;
  return jsonb_build_object('ok', true, 'room', rc, 'tv_key', v_key);
end $$;
revoke all on function public.byo_hotel_claim_tv(text) from public;
grant execute on function public.byo_hotel_claim_tv(text) to anon, authenticated;

-- The three TV functions gain a key. The old one-argument calls keep working (the key defaults to
-- null), which is what lets TVs on the previous app version carry on until they update.
drop function if exists public.byo_hotel_poll(text);
create or replace function public.byo_hotel_poll(p_room text, p_tv_key text default null)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare e byo.hotel_events; rc text := byo._room(p_room);
begin
  if not byo._hotel_tv_ok(rc, p_tv_key) then
    -- a caller that sent a key gets told it was refused; one that sent none learns nothing
    if coalesce(p_tv_key, '') <> '' then return jsonb_build_object('error', 'key'); end if;
    return null;
  end if;
  update byo.hotel_events set delivered_at = now()
   where id = (select id from byo.hotel_events
                where room = rc and delivered_at is null
                  and created_at > now() - interval '10 minutes'
                order by id limit 1 for update skip locked)
  returning * into e;
  if e.id is null then return null; end if;
  return jsonb_build_object('name', e.guest_name);
end $$;
revoke all on function public.byo_hotel_poll(text, text) from public;
grant execute on function public.byo_hotel_poll(text, text) to anon, authenticated;

drop function if exists public.byo_hotel_get_config(text);
create or replace function public.byo_hotel_get_config(p_room text, p_tv_key text default null)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare h byo.hotels; rc text := byo._room(p_room);
begin
  select * into h from byo.hotels where code = byo._room_hotel(p_room);
  if h.code is null then return null; end if;
  if not byo._hotel_tv_ok(rc, p_tv_key) then return null; end if;
  return coalesce(h.config, '{}'::jsonb) || jsonb_build_object('hotelCode', h.code, 'room', rc,
         'hotelName', coalesce(nullif(h.config->>'hotelName',''), h.name));
end $$;
revoke all on function public.byo_hotel_get_config(text, text) from public;
grant execute on function public.byo_hotel_get_config(text, text) to anon, authenticated;

drop function if exists public.byo_hotel_request(text, text, text);
create or replace function public.byo_hotel_request(p_room text, p_kind text, p_note text, p_tv_key text default null)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare h byo.hotels; rc text := byo._room(p_room); recent int;
begin
  select * into h from byo.hotels where code = byo._room_hotel(p_room);
  if h.code is null then return jsonb_build_object('ok', false, 'error', 'unknown room'); end if;
  if not byo._hotel_tv_ok(rc, p_tv_key) then return jsonb_build_object('ok', false, 'error', 'not allowed'); end if;
  select count(*) into recent from byo.hotel_requests where room = rc and created_at > now() - interval '1 minute';
  if recent >= 5 then return jsonb_build_object('ok', false, 'error', 'slow down'); end if;
  insert into byo.hotel_requests (hotel, room, kind, note)
  values (h.code, rc, left(coalesce(nullif(trim(p_kind), ''), 'other'), 20), left(coalesce(p_note, ''), 200));
  return jsonb_build_object('ok', true);
end $$;
revoke all on function public.byo_hotel_request(text, text, text, text) from public;
grant execute on function public.byo_hotel_request(text, text, text, text) to anon, authenticated;

notify pgrst, 'reload schema';

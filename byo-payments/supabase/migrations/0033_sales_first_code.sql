-- 0033_sales_first_code.sql
-- Run once in the Supabase SQL editor, after 0032. Safe to re-run.
--
-- Two problems with salesperson sign-in:
--
-- 1. A new or reset account started with the last 4 digits of its own phone number as the
--    password, and that password could sign in and set the real PIN. Anyone who knew a
--    salesperson's number could take the account before they did. Now support gets a random
--    6-digit code to pass on. It works for 24 hours and only to choose a PIN.
--
-- 2. The "8 wrong tries" lock read the counter without holding the row, so requests sent at the
--    same moment all saw the old count and slipped past it. The row is now locked while it is
--    checked, each caller address has its own limit, and a new PIN must be 6 digits.
--
-- Accounts that are still waiting on a last-4-digits password are expired by this file. Use
-- "Reset" on each in the support console to hand out a proper code.

alter table byo.sales_agents add column if not exists first_code_expires_at timestamptz;
update byo.sales_agents set first_code_expires_at = now() where must_change and first_code_expires_at is null;

-- six random digits from the database's secure generator, not random()
create or replace function byo._first_code() returns text
language sql volatile security definer set search_path = byo, public, extensions as $$
    select lpad(((('x' || encode(gen_random_bytes(4), 'hex'))::bit(32)::bigint) % 1000000)::text, 6, '0')
$$;
revoke all on function byo._first_code() from public, anon, authenticated;

create or replace function byo._admin_top(p_action text, p_args jsonb default '{}'::jsonb)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
-- top layer: salespeople (phone, KSh rate, commission), pool list/reveal; everything else goes to byo._admin_ref
declare a jsonb := coalesce(p_args, '{}'::jsonb); v_by text := left(coalesce(nullif(trim(a->>'agent'), ''), 'support'), 60);
        v_digits text; v_key text; v_name text; v_email text; v_code text; v_rate numeric; v_act boolean; v_id uuid; v_last4 text; v_first text; r jsonb; c byo.conn_pool; v_out jsonb;
begin
    if p_action = 'fleet.sales_list' then
        select jsonb_build_object('ok', true,
                 'agents', coalesce(jsonb_agg(e order by (e->>'created_at') desc), '[]'::jsonb),
                 'totals', jsonb_build_object(
                    'agents', count(*) filter (where (e->>'active')::boolean),
                    'referrals', coalesce(sum((e->>'referrals')::int), 0),
                    'active_7d', coalesce(sum((e->>'active_7d')::int), 0),
                    'trials', coalesce(sum((e->>'trials')::int), 0),
                    'paying', coalesce(sum((e->>'paying')::int), 0),
                    'months', coalesce(sum((e->>'months')::numeric), 0),
                    'commission', coalesce(sum((e->>'commission')::numeric), 0)))
          into v_out
          from (
            select jsonb_build_object('id', g.id, 'name', g.name, 'email', g.email, 'phone', g.phone, 'code', g.code, 'code_set', coalesce(g.code_set, false),
                    'rate', g.rate_kes, 'active', g.active, 'must_change', coalesce(g.must_change, false), 'last_login', g.last_login, 'created_at', g.created_at,
                    'referrals', s.n, 'active_7d', s.a7, 'trials', s.tr, 'paying', s.pay, 'months', round(s.mo, 2), 'commission', round(s.mo * g.rate_kes),
                    'paid', (select coalesce(jsonb_object_agg(cur, amt), '{}'::jsonb) from (select coalesce(p.currency,'?') cur, sum(p.amount) amt from byo.pay_received p join byo.referrals rr on rr.device_key = p.device_key where rr.agent_id = g.id and p.status in ('matched','held') group by 1) q)) e
              from byo.sales_agents g
              cross join lateral (
                select count(*) n,
                       count(*) filter (where exists(select 1 from byo.device_activity da where da.device_key = rf.device_key and da.day > (now() at time zone 'Africa/Nairobi')::date - 7)) a7,
                       count(*) filter (where exists(select 1 from byo.pay_received p where p.device_key = rf.device_key and p.status in ('matched','held'))) pay,
                       count(*) filter (where not exists(select 1 from byo.pay_received p where p.device_key = rf.device_key and p.status in ('matched','held'))
                                          and exists(select 1 from byo.device_flags f where f.device_key = rf.device_key and f.flags->'access'->>'state' = 'active' and (f.flags->'access'->>'until')::timestamptz > now())) tr,
                       coalesce(sum(byo._pay_months(rf.device_key)), 0) mo
                  from byo.referrals rf where rf.agent_id = g.id) s
          ) z;
        return v_out;
    end if;

    if p_action = 'fleet.sales_customers' then
        return jsonb_build_object('ok', true, 'customers', byo._sales_customers(nullif(a->>'id','')::uuid));
    end if;

    if p_action = 'fleet.pool_list' then
        return jsonb_build_object('ok', true,
            'counts', (select jsonb_build_object('available', count(*) filter (where status='available'), 'assigned', count(*) filter (where status='assigned'), 'disabled', count(*) filter (where status='disabled')) from byo.conn_pool),
            'alerts', (select coalesce(jsonb_agg(jsonb_build_object('id', id, 'kind', kind, 'message', message, 'created_at', created_at) order by created_at desc), '[]'::jsonb) from byo.admin_alerts where resolved_at is null),
            'trial_days', coalesce((select (value)::text::int from byo.app_config where key = 'activation_trial_days'), 7),
            'items', (select coalesce(jsonb_agg(x order by (x->>'sort'), (x->>'created_at') desc), '[]'::jsonb) from (
                select jsonb_build_object('id', p.id, 'mode', p.mode, 'name', p.name, 'server', p.server, 'url', case when p.url is null then null else regexp_replace(p.url, '(password|pass|pwd)=[^&]*', '\1=***', 'gi') end,
                    'username', p.username, 'status', p.status, 'created_at', p.created_at, 'assigned_at', p.assigned_at,
                    'trial_days', coalesce(pv.trial_days, (select (value)::text::int from byo.app_config where key = 'activation_trial_days'), 7),
                    'assigned_tv', case when p.assigned_device_key is null then null else upper(right(p.assigned_device_key, 6)) end,
                    'agent', g.name, 'sort', case p.status when 'available' then '1' when 'assigned' then '2' else '3' end) x
                  from byo.conn_pool p left join byo.sales_agents g on g.id = p.assigned_agent_id left join byo.provisions pv on pv.pool_id = p.id
                 order by p.created_at desc limit 600) t));
    end if;

    -- the console shows passwords masked; the real one is fetched only when the eye or Copy is pressed (and logged)
    if p_action = 'fleet.pool_reveal' then
        select * into c from byo.conn_pool where id = nullif(a->>'id','')::uuid;
        if not found then return jsonb_build_object('ok', false, 'error', 'That connection no longer exists.'); end if;
        insert into byo.support_audit(device_key, actor, action, detail) values (null, v_by, 'pool.reveal', jsonb_build_object('id', c.id));
        return jsonb_build_object('ok', true, 'mode', c.mode, 'password', c.password, 'url', c.url);
    end if;

    -- create with a phone number: a random one-time code, shown once to support, good for 24 hours
    if p_action = 'fleet.sales_save' and nullif(a->>'id','') is null and nullif(trim(coalesce(a->>'phone','')), '') is not null then
        v_digits := regexp_replace(a->>'phone', '\D', '', 'g');
        if length(v_digits) < 9 or length(v_digits) > 15 then return jsonb_build_object('ok', false, 'error', 'Enter the full phone number, for example 0712345678 or +254712345678'); end if;
        v_key := right(v_digits, 9); v_first := byo._first_code();
        v_name := left(trim(coalesce(a->>'name','')), 80); v_email := nullif(lower(trim(coalesce(a->>'email',''))), '');
        v_code := upper(trim(coalesce(a->>'code',''))); v_rate := coalesce(nullif(a->>'rate','')::numeric, 100); v_act := coalesce((a->>'active')::boolean, true);
        if v_name = '' then return jsonb_build_object('ok', false, 'error', 'Name is required'); end if;
        if v_rate < 0 or v_rate > 100000 then return jsonb_build_object('ok', false, 'error', 'Commission must be between 0 and 100000 KSh per paid month'); end if;
        if v_email is not null and v_email !~ '^[^@\s]+@[^@\s]+\.[^@\s]+$' then return jsonb_build_object('ok', false, 'error', 'That email does not look right (or leave it empty)'); end if;
        if v_code <> '' and v_code !~ '^[A-Z0-9][A-Z0-9-]{2,18}[A-Z0-9]$' then return jsonb_build_object('ok', false, 'error', 'Code must be 4 to 20 letters or numbers'); end if;
        begin
            insert into byo.sales_agents(name, email, phone, phone_key, code, rate_kes, pass_hash, active, must_change, first_code_expires_at)
            values (v_name, v_email, a->>'phone', v_key, nullif(v_code,''), v_rate, crypt(v_first, gen_salt('bf')), v_act, true, now() + interval '24 hours') returning id into v_id;
        exception when unique_violation then return jsonb_build_object('ok', false, 'error', 'That phone number, email or code is already used'); end;
        return jsonb_build_object('ok', true, 'id', v_id, 'code', nullif(v_code,''), 'first_code', v_first, 'first_password', v_first);
    end if;

    -- reset: a fresh one-time code, shown once to support, and a new PIN must be chosen again
    if p_action = 'fleet.sales_save' and nullif(a->>'id','') is not null and coalesce((a->>'reset_default')::boolean, false) then
        v_id := (a->>'id')::uuid;
        v_first := byo._first_code();
        update byo.sales_agents set pass_hash = crypt(v_first, gen_salt('bf')), must_change = true, fails = 0,
               first_code_expires_at = now() + interval '24 hours' where id = v_id;
        if not found then return jsonb_build_object('ok', false, 'error', 'Salesperson not found'); end if;
        delete from byo.sales_sessions where agent_id = v_id;
        return jsonb_build_object('ok', true, 'id', v_id, 'first_code', v_first);
    end if;

    -- any other salesperson save (edit, switch on/off, create with email): the lower layer does it, then the KSh rate is applied
    if p_action = 'fleet.sales_save' then
        v_rate := nullif(a->>'rate','')::numeric;
        if v_rate is not null and (v_rate < 0 or v_rate > 100000) then return jsonb_build_object('ok', false, 'error', 'Commission must be between 0 and 100000 KSh per paid month'); end if;
        r := byo._admin_ref(p_action, a - 'rate');
        if v_rate is not null and coalesce((r->>'ok')::boolean, false) and nullif(r->>'id','') is not null then
            update byo.sales_agents set rate_kes = v_rate where id = (r->>'id')::uuid;
        end if;
        return r;
    end if;

    return byo._admin_ref(p_action, p_args);
end $$;
revoke all on function byo._admin_top(text, jsonb) from public, anon, authenticated;

create or replace function public.byo_sales_login(p_email text, p_password text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare a byo.sales_agents; v_id text := btrim(coalesce(p_email,'')); v_digits text := regexp_replace(btrim(coalesce(p_email,'')), '\D', '', 'g'); v_tok text;
        v_ip text := coalesce(current_setting('request.headers', true)::jsonb->>'x-forwarded-for', 'anon');
begin
    -- one caller cannot hammer many accounts
    if not byo._rl('saleslogin:' || left(v_ip, 80), 20, 900) then return jsonb_build_object('ok', false, 'error', 'Too many tries. Wait 15 minutes and try again.'); end if;
    -- hold the row while the counter is read and written, so tries sent together are counted one by one
    if position('@' in v_id) > 0 then select * into a from byo.sales_agents where lower(email) = lower(v_id) for update;
    elsif length(v_digits) >= 9 then select * into a from byo.sales_agents where phone_key = right(v_digits, 9) for update; end if;
    if a.id is null then perform pg_sleep(0.4); return jsonb_build_object('ok', false, 'error', 'Wrong phone number or password.'); end if;
    if a.fails >= 8 and a.last_fail > now() - interval '15 minutes' then return jsonb_build_object('ok', false, 'error', 'Too many tries. Wait 15 minutes and try again.'); end if;
    if not a.active or a.pass_hash <> crypt(coalesce(p_password,''), a.pass_hash) then
        update byo.sales_agents set fails = case when last_fail > now() - interval '15 minutes' then fails + 1 else 1 end, last_fail = now() where id = a.id;
        return jsonb_build_object('ok', false, 'error', case when a.active then 'Wrong phone number or password.' else 'This account is switched off.' end);
    end if;
    -- a one-time code that was never used stops working after 24 hours
    if a.must_change and (a.first_code_expires_at is null or a.first_code_expires_at < now()) then
        return jsonb_build_object('ok', false, 'error', 'That first code has expired. Ask support for a new one.');
    end if;
    v_tok := encode(gen_random_bytes(32), 'hex');
    insert into byo.sales_sessions(token_hash, agent_id, expires_at) values (encode(digest(v_tok, 'sha256'), 'hex'), a.id, now() + interval '30 days');
    delete from byo.sales_sessions where expires_at < now();
    update byo.sales_agents set fails = 0, last_login = now() where id = a.id;
    return jsonb_build_object('ok', true, 'token', v_tok, 'must_change', a.must_change);
end $$;
revoke all on function public.byo_sales_login(text,text) from public;
grant execute on function public.byo_sales_login(text,text) to anon, authenticated;

create or replace function public.byo_sales_change_password(p_token text, p_old text, p_new text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare a byo.sales_agents;
begin
    a := byo._agent_any(p_token);
    if a.id is null then return jsonb_build_object('ok', false, 'auth', true, 'error', 'Please sign in again.'); end if;
    if a.pass_hash <> crypt(coalesce(p_old,''), a.pass_hash) then return jsonb_build_object('ok', false, 'error', 'Your current PIN or code is not right.'); end if;
    if a.must_change and (a.first_code_expires_at is null or a.first_code_expires_at < now()) then
        return jsonb_build_object('ok', false, 'error', 'That first code has expired. Ask support for a new one.');
    end if;
    if coalesce(p_new,'') !~ '^[0-9]{6}$' then return jsonb_build_object('ok', false, 'error', 'Your new PIN must be exactly 6 digits.'); end if;
    if p_new = p_old then return jsonb_build_object('ok', false, 'error', 'Choose a different PIN from the code you were given.'); end if;
    update byo.sales_agents set pass_hash = crypt(p_new, gen_salt('bf')), must_change = false, fails = 0, first_code_expires_at = null where id = a.id;
    delete from byo.sales_sessions where agent_id = a.id and token_hash <> encode(digest(p_token, 'sha256'), 'hex');
    return jsonb_build_object('ok', true);
end $$;
revoke all on function public.byo_sales_change_password(text,text,text) from public;
grant execute on function public.byo_sales_change_password(text,text,text) to anon, authenticated;

notify pgrst, 'reload schema';

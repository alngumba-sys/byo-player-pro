-- ============================================================================
-- 0035: one phone number, one waiting payment.
--
-- byo_pay_start accepted any phone number, so a second TV could enter a number that was already
-- about to pay for another TV and end up with that person's plan. The request is now refused while
-- the same number has a payment waiting on another TV for the same method (M-Pesa, telebirr, mobile money).
-- Everything else in the function is unchanged from 0015.
--
-- Builds on 0015 and 0032. Safe to run more than once. Run in the Supabase SQL Editor for BYO Tv.
-- ============================================================================

create or replace function public.byo_pay_start(p_device_key text, p_country text, p_plan text, p_phone text)
returns jsonb language plpgsql security definer set search_path = byo, public, extensions as $$
declare c jsonb; pl jsonb; v_cc text := upper(coalesce(p_country,'')); v_method text; v_phone text; v_id uuid; v_n int;
begin
    if coalesce(trim(p_device_key),'') = '' or length(p_device_key) > 120 then return jsonb_build_object('ok', false, 'error', 'bad device'); end if;
    select cfg->v_cc into c from byo.pay_config where id = 1;
    if c is null then return jsonb_build_object('ok', false, 'error', 'Payments are not available in your country yet.'); end if;
    v_method := c->>'method';
    if coalesce(c->>'number','') = '' then return jsonb_build_object('ok', false, 'error', 'Payments are being set up. Please try again soon.'); end if;
    select p into pl from jsonb_array_elements(c->'plans') p where p->>'code' = p_plan and coalesce((p->>'on')::boolean, true) limit 1;
    if pl is null then return jsonb_build_object('ok', false, 'error', 'That plan is not available. Choose another.'); end if;
    v_phone := byo._intl(p_phone, byo._cc(v_method));
    if v_method = 'mpesa' and v_phone !~ '^254[17][0-9]{8}$' then return jsonb_build_object('ok', false, 'error', 'Enter your Safaricom M-Pesa number, like 0712 345 678.'); end if;
    if v_method = 'telebirr' and v_phone !~ '^251[79][0-9]{8}$' then return jsonb_build_object('ok', false, 'error', 'Enter your telebirr number, like 0912 345 678.'); end if;
    if v_method = 'tzmm' and v_phone !~ '^255[67][0-9]{8}$' then return jsonb_build_object('ok', false, 'error', 'Enter your M-Pesa, Tigo Pesa or Airtel Money number, like 0712 345 678.'); end if;
    select count(*) into v_n from byo.pay_requests where device_key = p_device_key and created_at > now() - interval '1 hour';
    if v_n >= 15 then return jsonb_build_object('ok', false, 'error', 'Too many tries. Please wait a few minutes.'); end if;
    -- A payment is matched to a request by the payer's phone number. If the same number could be waiting on two TVs,
    -- a second TV could type someone else's number and collect the plan that person pays for. So a number can be
    -- waiting on one TV at a time. (When two requests do match, the oldest one gets the payment: see 0032.)
    if exists (select 1 from byo.pay_requests q where q.method = v_method and q.phone = v_phone and q.device_key <> p_device_key
                  and q.status in ('pending','partial') and q.expires_at > now()) then
        return jsonb_build_object('ok', false, 'error', 'This number already has a payment waiting on another TV. Finish that one first, or use a different number.');
    end if;
    -- one open request per TV: the newest choice wins
    update byo.pay_requests set status = 'cancelled' where device_key = p_device_key and status in ('pending','partial');
    insert into byo.pay_requests(device_key, country, method, currency, plan_code, plan_name, days, amount, phone)
    values (p_device_key, v_cc, v_method, c->>'currency', pl->>'code', pl->>'name', (pl->>'days')::int, (pl->>'amount')::numeric, v_phone)
    returning id into v_id;
    return jsonb_build_object('ok', true, 'id', v_id, 'method', v_method, 'currency', c->>'currency', 'amount', (pl->>'amount')::numeric,
        'plan', pl->>'name', 'days', (pl->>'days')::int, 'number', c->>'number', 'name', c->>'name', 'phone', v_phone,
        'expires_at', now() + interval '2 hours');
end; $$;
revoke all on function public.byo_pay_start(text,text,text,text) from public;
grant execute on function public.byo_pay_start(text,text,text,text) to anon, authenticated;

notify pgrst, 'reload schema';

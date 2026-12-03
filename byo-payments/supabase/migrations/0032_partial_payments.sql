-- 0032_partial_payments.sql
-- Run once in the Supabase SQL editor. Safe to re-run.
--
-- A plan paid in two or more parts never switched on. The collector compared each incoming
-- payment with the full plan price on its own, so 8 and then 7 against a price of 15 were both
-- "partial" for ever, even though paid_amount had reached 15.
--
-- Now the running total decides: once earlier parts plus this payment reach the price, the days
-- are granted. The duplicate check and the "held" path (TV disabled by support) are unchanged.
-- Matching also looks at what is still owed, and prefers the oldest open request when two fit.

create or replace function public.byo_collector_ingest(p_key text, p_items jsonb)
returns jsonb language plpgsql security definer set search_path = byo, public as $$
declare v_hash text; it jsonb; v_out jsonb := '[]'::jsonb; v_method text; v_txn text; v_amt numeric; v_mask text;
        v_pre text; v_suf text; v_total numeric; r byo.pay_requests%rowtype; v_pid uuid; v_until timestamptz; v_res text; v_det text; v_by text;
begin
    select collector_key_hash into v_hash from byo.pay_config where id = 1;
    if v_hash is null then return jsonb_build_object('ok', false, 'error', 'Set a collector key in the support console first.'); end if;
    if byo._sha(coalesce(p_key, '')) <> v_hash then return jsonb_build_object('ok', false, 'error', 'unauthorized'); end if;

    for it in select * from jsonb_array_elements(coalesce(p_items, '[]'::jsonb)) loop
        v_method := lower(coalesce(it->>'method', ''));
        v_txn := upper(left(coalesce(it->>'txn', ''), 40));
        begin v_amt := (it->>'amount')::numeric; exception when others then v_amt := null; end;
        v_mask := left(coalesce(it->>'payer_masked', ''), 40);
        if v_method not in ('mpesa','telebirr','tzmm') or v_txn = '' or v_amt is null or v_amt <= 0 then
            v_out := v_out || jsonb_build_object('txn', v_txn, 'result', 'rejected', 'detail', 'missing method, reference or amount');
            continue;
        end if;
        if exists (select 1 from byo.pay_received where method = v_method and txn_id = v_txn) then
            v_out := v_out || (select jsonb_build_object('txn', v_txn, 'result', 'duplicate', 'detail', 'already received: ' || status, 'tv', upper(right(coalesce(device_key,''), 6)))
                               from byo.pay_received where method = v_method and txn_id = v_txn);
            continue;
        end if;

        -- payer digits the SMS shows: first part before the stars, last part after them
        v_pre := byo._intl(split_part(v_mask, '*', 1), byo._cc(v_method));
        v_suf := regexp_replace(regexp_replace(v_mask, '^.*\*', ''), '\D', '', 'g');
        if position('*' in v_mask) = 0 then v_suf := right(v_pre, 3); end if;

        select * into r from byo.pay_requests q
         where q.method = v_method and q.status in ('pending','partial') and q.expires_at > now() - interval '30 minutes'
           and length(v_suf) >= 3 and q.phone like '%' || v_suf
           and (length(v_pre) < 4 or q.phone like v_pre || '%')
         -- what is still owed decides the match, so a second part-payment finds its own request;
         -- between equal candidates the oldest wins, so a newer request cannot hijack a payment
         order by (q.amount - coalesce(q.paid_amount, 0) <= v_amt) desc,
                  case when q.amount - coalesce(q.paid_amount, 0) <= v_amt then q.amount end desc nulls last, q.created_at asc
         limit 1;
        v_total := coalesce(r.paid_amount, 0) + v_amt;

        v_by := case when v_method = 'mpesa' then 'M-Pesa' when v_method = 'tzmm' then 'Mobile money' else 'telebirr' end;
        if r.id is null then
            v_res := 'unmatched'; v_det := 'no TV is waiting for a payment from ' || coalesce(nullif(v_mask,''), 'this number');
        elsif v_total < r.amount then
            -- everything paid so far counts, not just this message
            v_res := 'partial'; v_det := 'paid ' || v_total || ' so far, the ' || r.plan_name || ' plan is ' || r.amount;
            update byo.pay_requests set status = 'partial', paid_amount = v_total where id = r.id;
        else
            v_until := byo._grant_days(r.device_key, r.days, v_by, r.plan_name, v_txn);
            if v_until is null then
                v_res := 'held'; v_det := 'TV ' || upper(right(r.device_key, 6)) || ' is disabled by support; payment kept';
            else
                v_res := 'matched'; v_det := r.plan_name || ' for TV ' || upper(right(r.device_key, 6)) || ', on until ' || to_char(v_until at time zone 'Africa/Nairobi', 'DD Mon HH24:MI');
            end if;
        end if;

        insert into byo.pay_received(method, txn_id, amount, currency, payer_name, payer_masked, paid_at, status, request_id, device_key, note, raw)
        values (v_method, v_txn, v_amt, coalesce(nullif(it->>'currency',''), case when v_method = 'telebirr' then 'ETB' when v_method = 'tzmm' then 'TZS' else 'KES' end), left(it->>'payer_name', 80), v_mask,
                case when coalesce(it->>'paid_at','') ~ '^\d{4}-' then (it->>'paid_at')::timestamptz else null end,
                v_res, r.id, r.device_key, v_det, left(it->>'raw', 1000))
        returning id into v_pid;
        if v_res in ('matched','held') then
            update byo.pay_requests set status = 'paid', paid_amount = v_total, paid_at = now(), payment_id = v_pid, granted_until = v_until where id = r.id;
        end if;
        v_out := v_out || jsonb_build_object('txn', v_txn, 'result', v_res, 'detail', v_det, 'tv', case when r.id is null then null else upper(right(r.device_key, 6)) end);
        r := null;
    end loop;
    return jsonb_build_object('ok', true, 'results', v_out);
end; $$;
revoke all on function public.byo_collector_ingest(text, jsonb) from public;
grant execute on function public.byo_collector_ingest(text, jsonb) to anon, authenticated;

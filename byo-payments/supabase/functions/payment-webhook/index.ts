// Provider callbacks land here: ?provider=daraja | flutterwave | paystack | stripe
// Each branch must VERIFY the callback (signature / re-query the provider) before calling
// byo.complete_intent, which marks the intent paid once and extends the subscription.
//
// TODO(integration): add signature verification for your card provider. Never trust the body alone.
// Daraja needs the same MPESA_* secrets as mpesa-stk-push.
import { serviceClient, json, preflight } from "../_shared/util.ts";

// Ask Safaricom what happened to an STK request. "paid" only when Safaricom says ResultCode 0.
async function darajaQuery(checkoutId: string): Promise<"paid" | "failed" | "unknown"> {
  const key = Deno.env.get("MPESA_CONSUMER_KEY"), secret = Deno.env.get("MPESA_CONSUMER_SECRET");
  const shortcode = Deno.env.get("MPESA_SHORTCODE"), passkey = Deno.env.get("MPESA_PASSKEY");
  if (!key || !secret || !shortcode || !passkey) return "unknown";
  const host = Deno.env.get("MPESA_ENV") === "production" ? "https://api.safaricom.co.ke" : "https://sandbox.safaricom.co.ke";
  try {
    const tok = await fetch(host + "/oauth/v1/generate?grant_type=client_credentials", { headers: { Authorization: "Basic " + btoa(key + ":" + secret) } });
    if (!tok.ok) return "unknown";
    const access = (await tok.json()).access_token;
    const ts = new Date().toISOString().replace(/\D/g, "").slice(0, 14);
    const res = await fetch(host + "/mpesa/stkpushquery/v1/query", {
      method: "POST", headers: { Authorization: "Bearer " + access, "content-type": "application/json" },
      body: JSON.stringify({ BusinessShortCode: shortcode, Password: btoa(shortcode + passkey + ts), Timestamp: ts, CheckoutRequestID: checkoutId }),
    });
    const out: any = await res.json().catch(() => ({}));
    if (!res.ok || out.ResponseCode !== "0" || out.ResultCode === undefined) return "unknown";   // includes "still being processed"
    return String(out.ResultCode) === "0" ? "paid" : "failed";
  } catch { return "unknown"; }
}

Deno.serve(async (req) => {
  const pf = preflight(req); if (pf) return pf;
  const provider = new URL(req.url).searchParams.get("provider") ?? "";
  const body: any = await req.json().catch(() => ({}));
  const db = serviceClient();

  if (provider === "daraja") {
    // Safaricom STK callback: Body.stkCallback.{CheckoutRequestID, ResultCode}.
    // Anyone can post to this address, so the body proves nothing. It is only a hint to go and ask Safaricom:
    // the intent must be one we created, Safaricom itself must say that request was paid, and the amount must cover the plan.
    const cb = body?.Body?.stkCallback;
    const ref = String(cb?.CheckoutRequestID ?? "");
    if (!ref || ref.length > 80) return json({ ResultCode: 0, ResultDesc: "ignored" });
    const { data: intent } = await db.from("payment_intents").select("provider_ref,status,amount_minor,provider")
      .eq("provider_ref", ref).eq("provider", "daraja").maybeSingle();
    if (!intent || intent.status === "paid") return json({ ResultCode: 0, ResultDesc: "Accepted" });

    const q = await darajaQuery(ref);
    if (q === "paid") {
      // The STK request was raised by us for the plan price, so a paid request is the full amount. When the callback
      // also states an amount, it has to agree.
      const items: any[] = cb?.CallbackMetadata?.Item ?? [];
      const amt = Number(items.find((i) => i?.Name === "Amount")?.Value ?? NaN);
      const due = Math.round(Number(intent.amount_minor) / 100);
      if (Number.isFinite(amt) && amt < due) {
        await db.from("payment_intents").update({ raw: { note: "amount below plan price", callback: body }, updated_at: new Date().toISOString() })
          .eq("provider_ref", ref).neq("status", "paid");
        return json({ ResultCode: 0, ResultDesc: "Accepted" });
      }
      await db.rpc("complete_intent", { p_provider_ref: ref, p_raw: body });
    } else if (q === "failed") {
      await db.from("payment_intents").update({ status: "failed", raw: body, updated_at: new Date().toISOString() })
        .eq("provider_ref", ref).neq("status", "paid");
    }
    // "unknown" (Safaricom not reachable, or still processing): leave the intent pending. Nothing is activated on the
    // caller's word alone.
    return json({ ResultCode: 0, ResultDesc: "Accepted" });
  }

  // TODO: card providers. Verify first, then:
  //   await db.rpc("complete_intent", { p_provider_ref: <your tx_ref>, p_raw: body });
  return json({ ok: false, error: "provider not configured" }, 400);
});

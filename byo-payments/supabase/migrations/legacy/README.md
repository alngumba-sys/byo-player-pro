# Legacy migrations: do not run on a new database

These four files belong to the first billing design (Ethiopia only, driven by Edge Functions:
device-start, billing-status, start-activation, activation-status). That design was replaced by
the RPC based one that starts at 0006, and the app no longer calls those functions.

They are kept for the record only. They cannot be replayed next to the pairing schema:
`0001_schema.sql` and `byo-pairing/schema.sql` both create a table called `byo.devices`, with
different columns, so whichever runs second fails.

## Order for a new database

1. `byo-pairing/schema.sql`
2. `byo-pairing/0004_...sql` up to the highest number in that folder, in order
3. `byo-payments/supabase/migrations/0006_...sql` up to the highest number, in order
   (`0018b` runs straight after `0018`)

Every file is safe to run more than once.

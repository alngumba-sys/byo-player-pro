-- 0040_promo_bucket.sql
-- A public bucket for promo banner artwork uploaded from the support console.
-- The console uploads through the admin edge function (service role); the TVs only read.
-- Safe to run more than once.

insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
values ('promo', 'promo', true, 4194304,
        array['image/png','image/jpeg','image/jpg','image/webp','image/gif','image/svg+xml'])
on conflict (id) do update
   set public = true,
       file_size_limit = 4194304,
       allowed_mime_types = excluded.allowed_mime_types;

-- anyone (including a TV with no sign-in) may read a promo picture
drop policy if exists "promo read" on storage.objects;
create policy "promo read" on storage.objects for select using (bucket_id = 'promo');

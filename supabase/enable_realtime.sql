-- Jalankan sekali di Supabase Dashboard > SQL Editor.
-- Menyiapkan akses chat untuk pengguna login dan mengaktifkan Supabase Realtime.

alter table public.messages enable row level security;

grant select, insert on table public.messages to authenticated;
revoke all on table public.messages from anon;

drop policy if exists "chat participants can read messages" on public.messages;
create policy "chat participants can read messages"
    on public.messages
    for select
    to authenticated
    using (
        lower(buyer_email) = lower((select auth.jwt() ->> 'email'))
        or lower(sender_email) = lower((select auth.jwt() ->> 'email'))
        or exists (
            select 1
            from public.products
            where products.id = messages.product_id
              and products.seller_id = (select auth.uid())
        )
    );

drop policy if exists "chat participants can send messages" on public.messages;
create policy "chat participants can send messages"
    on public.messages
    for insert
    to authenticated
    with check (
        lower(sender_email) = lower((select auth.jwt() ->> 'email'))
        and (
            lower(buyer_email) = lower((select auth.jwt() ->> 'email'))
            or exists (
                select 1
                from public.products
                where products.id = messages.product_id
                  and products.seller_id = (select auth.uid())
            )
        )
    );

do $$
begin
    if not exists (
        select 1 from pg_publication_tables
        where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'messages'
    ) then
        alter publication supabase_realtime add table public.messages;
    end if;
end
$$;

do $$
begin
    if not exists (
        select 1 from pg_publication_tables
        where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'products'
    ) then
        alter publication supabase_realtime add table public.products;
    end if;
end
$$;

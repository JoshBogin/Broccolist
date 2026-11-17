-- Phase 3: client-generated UUID primary keys.
--
-- Offline-first means a row must have its final id before it reaches the
-- server. This replaces the integer ids on `lists`, `sections` and `items`
-- (and the foreign keys between them) with UUIDs. Existing rows are kept:
-- each gets a fresh UUID and children are re-pointed at their parent's.
--
-- BEFORE RUNNING
--   * Builds older than Phase 3 send integer ids and stop working against the
--     database once this has run. Run it when you switch to the Phase 3 build.
--   * This DROPS AND RECREATES the row-level-security policies on the three
--     tables, because the old ones reference the columns being replaced. The
--     new ones implement the rule the app has always relied on: you can see
--     and change a row only if you own the list it belongs to. If you have
--     added policies beyond that, re-add them afterwards. To see what is
--     there today:
--         select tablename, policyname, cmd, qual, with_check
--         from pg_policies
--         where schemaname = 'public' and tablename in ('lists', 'sections', 'items');
--   * Anything else that references these ids (another table's foreign key, a
--     view, a function) is dropped by the `cascade`s below. The app has none.
--
-- Run once in the Supabase SQL editor. It is one transaction: if any
-- statement fails, nothing changes. It is NOT safe to run twice.

begin;

-- 1. New id columns, filled for existing rows.
alter table public.lists    add column new_id uuid not null default gen_random_uuid();
alter table public.sections add column new_id uuid not null default gen_random_uuid();
alter table public.items    add column new_id uuid not null default gen_random_uuid();

alter table public.sections add column new_list_id uuid;
alter table public.items    add column new_section_id uuid;

update public.sections s
set new_list_id = l.new_id
from public.lists l
where s.list_id = l.id;

update public.items i
set new_section_id = s.new_id
from public.sections s
where i.section_id = s.id;

-- Rows whose parent no longer exists can't be reached by the app; with real
-- foreign keys (below) they can't be kept either.
delete from public.items    where new_section_id is null;
delete from public.sections where new_list_id is null;

-- 2. Drop the policies, which pin the old columns in place.
do $$
declare
    p record;
begin
    for p in
        select tablename, policyname
        from pg_policies
        where schemaname = 'public' and tablename in ('lists', 'sections', 'items')
    loop
        execute format('drop policy %I on public.%I', p.policyname, p.tablename);
    end loop;
end $$;

-- 3. Swap the columns. Dropping the old ones takes their primary keys,
--    foreign keys, sequences and indexes with them.
alter table public.items    drop column section_id cascade;
alter table public.sections drop column list_id cascade;
alter table public.items    drop column id cascade;
alter table public.sections drop column id cascade;
alter table public.lists    drop column id cascade;

alter table public.lists    rename column new_id to id;
alter table public.sections rename column new_id to id;
alter table public.items    rename column new_id to id;
alter table public.sections rename column new_list_id to list_id;
alter table public.items    rename column new_section_id to section_id;

alter table public.lists    add primary key (id);
alter table public.sections add primary key (id);
alter table public.items    add primary key (id);

alter table public.sections alter column list_id set not null;
alter table public.items    alter column section_id set not null;

-- Deleting a list removes its sections; deleting a section removes its items.
alter table public.sections
    add constraint sections_list_id_fkey
    foreign key (list_id) references public.lists (id) on delete cascade;
alter table public.items
    add constraint items_section_id_fkey
    foreign key (section_id) references public.sections (id) on delete cascade;

-- The app always sends an id; the default (kept from step 1) only covers rows
-- inserted by hand.

-- 4. Indexes for the app's reads (`where list_id = … order by position, id`).
create index if not exists lists_user_id_idx
    on public.lists (user_id);
create index if not exists sections_list_position_idx
    on public.sections (list_id, position);
create index if not exists items_section_position_idx
    on public.items (section_id, position);

-- 5. Row-level security: a row is yours if its list is yours.
--    Compared as text so this works whether `lists.user_id` is uuid or text.
alter table public.lists    enable row level security;
alter table public.sections enable row level security;
alter table public.items    enable row level security;

create policy "Owners manage their lists" on public.lists
    for all to authenticated
    using (user_id::text = (select auth.uid())::text)
    with check (user_id::text = (select auth.uid())::text);

create policy "Owners manage their sections" on public.sections
    for all to authenticated
    using (exists (
        select 1 from public.lists l
        where l.id = sections.list_id
          and l.user_id::text = (select auth.uid())::text
    ))
    with check (exists (
        select 1 from public.lists l
        where l.id = sections.list_id
          and l.user_id::text = (select auth.uid())::text
    ));

create policy "Owners manage their items" on public.items
    for all to authenticated
    using (exists (
        select 1 from public.sections s
        join public.lists l on l.id = s.list_id
        where s.id = items.section_id
          and l.user_id::text = (select auth.uid())::text
    ))
    with check (exists (
        select 1 from public.sections s
        join public.lists l on l.id = s.list_id
        where s.id = items.section_id
          and l.user_id::text = (select auth.uid())::text
    ));

commit;

-- Phase 3: what delta sync needs from the server.
--
--   * `updated_at` on lists / sections / items, set by a trigger on every
--     write. The app asks for "rows where updated_at > <the last one I saw>"
--     instead of re-downloading everything. It is stamped by the server so it
--     doesn't depend on any phone's clock.
--   * `deleted_at` on the same tables. The app no longer DELETEs rows; it
--     sets `deleted_at`, so that other devices can find out the row is gone
--     (a deleted row can't be returned by a query; a marked one can).
--   * `lists.edited_at` is bumped whenever one of the list's sections or
--     items changes, so "Jump back in" is ordered the same on every device.
--     (Until now only creating and renaming a list set it.)
--
-- Requires 002_uuid_ids.sql. Run once in the Supabase SQL editor; it is one
-- transaction, and safe to run again.
--
-- Builds from before this migration keep working against the database, with
-- one catch: they hard-delete rows, and a hard delete is invisible to delta
-- sync, so other devices on the new build won't notice until a full re-sync
-- (sign out and back in).

begin;

-- 1. Columns. Existing rows get the time of this migration, so every device
--    picks them all up on its first pull.
alter table public.lists    add column if not exists updated_at timestamptz not null default now();
alter table public.sections add column if not exists updated_at timestamptz not null default now();
alter table public.items    add column if not exists updated_at timestamptz not null default now();

alter table public.lists    add column if not exists deleted_at timestamptz;
alter table public.sections add column if not exists deleted_at timestamptz;
alter table public.items    add column if not exists deleted_at timestamptz;

-- 2. Stamp `updated_at` on every insert and update, whatever the client sent.
create or replace function public.set_updated_at()
returns trigger
language plpgsql
as $$
begin
    new.updated_at := now();
    return new;
end;
$$;

drop trigger if exists lists_set_updated_at    on public.lists;
drop trigger if exists sections_set_updated_at on public.sections;
drop trigger if exists items_set_updated_at    on public.items;

create trigger lists_set_updated_at
    before insert or update on public.lists
    for each row execute function public.set_updated_at();
create trigger sections_set_updated_at
    before insert or update on public.sections
    for each row execute function public.set_updated_at();
create trigger items_set_updated_at
    before insert or update on public.items
    for each row execute function public.set_updated_at();

-- 3. A change inside a list counts as an edit of the list. These run with
--    the caller's rights, so row-level security still applies: you can only
--    touch a list you are allowed to update.
create or replace function public.touch_list_from_section()
returns trigger
language plpgsql
as $$
begin
    update public.lists set edited_at = now() where id = new.list_id;
    return null;
end;
$$;

create or replace function public.touch_list_from_item()
returns trigger
language plpgsql
as $$
begin
    update public.lists l
    set edited_at = now()
    from public.sections s
    where s.id = new.section_id and l.id = s.list_id;
    return null;
end;
$$;

drop trigger if exists sections_touch_list on public.sections;
drop trigger if exists items_touch_list    on public.items;

create trigger sections_touch_list
    after insert or update on public.sections
    for each row execute function public.touch_list_from_section();
create trigger items_touch_list
    after insert or update on public.items
    for each row execute function public.touch_list_from_item();

-- 4. Delta pulls filter and sort on `updated_at`.
create index if not exists lists_updated_at_idx    on public.lists (updated_at);
create index if not exists sections_updated_at_idx on public.sections (updated_at);
create index if not exists items_updated_at_idx    on public.items (updated_at);

commit;

-- OPTIONAL — clearing out soft-deleted rows.
--
-- Marked rows are kept so that a device that has been offline can still learn
-- about the delete. They only need to outlive the longest such absence; 30
-- days is the PRD's figure. Deleting a list or section for real also removes
-- what was inside it (the foreign keys cascade).
--
-- Run by hand now and then:
--
--     delete from public.items    where deleted_at < now() - interval '30 days';
--     delete from public.sections where deleted_at < now() - interval '30 days';
--     delete from public.lists    where deleted_at < now() - interval '30 days';
--
-- or schedule it, if the pg_cron extension is enabled for the project
-- (Dashboard → Database → Extensions):
--
--     select cron.schedule(
--         'purge-deleted-list-rows', '0 4 * * *',
--         $$
--         delete from public.items    where deleted_at < now() - interval '30 days';
--         delete from public.sections where deleted_at < now() - interval '30 days';
--         delete from public.lists    where deleted_at < now() - interval '30 days';
--         $$
--     );
--
-- A device that stays offline for longer than the window and then syncs will
-- keep showing rows that were purged in the meantime, until it signs out and
-- back in.

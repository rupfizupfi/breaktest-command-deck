-- File metadata records its uploader, so an upload not yet attached to a test result is no longer
-- readable by every user. Portable SQL: runs on PostgreSQL and on H2 in MODE=PostgreSQL.

alter table file_metadata add column owner_id bigint;
alter table file_metadata add constraint fk_file_metadata_owner foreign key (owner_id) references application_user (id);

-- Backfill. No uploader was ever recorded, so an attached file takes its test result's owner. An
-- unattached file (or one whose result is shared) stays null, which only an ADMIN may read.
update file_metadata
set owner_id = (select t.owner_id from test_result t where t.id = file_metadata.test_result_id)
where test_result_id is not null;

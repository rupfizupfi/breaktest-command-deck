-- The profile-picture feature is gone and no entity maps application_user.profile_picture. V1 never
-- created the column; only databases ddl-auto built before Flyway carry it, hence "if exists".
alter table application_user drop column if exists profile_picture;

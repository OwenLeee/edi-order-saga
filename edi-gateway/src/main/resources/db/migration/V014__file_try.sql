-- Files that are being read now. A row that is still here afterwards means that the program stopped while it read the file.
create table file_try (
  file        text        primary key,      -- the name in the folder working
  tries       int         not null,
  last_try_at timestamptz not null
);

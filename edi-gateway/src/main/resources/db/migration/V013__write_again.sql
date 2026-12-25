-- An answer that is wanted once more, because its file was sent again. written_at stays the time of the first writing.
alter table reply_file add column write_again boolean not null default false;

drop index reply_file_waiting;
create index reply_file_waiting on reply_file (id) where written_at is null or write_again;

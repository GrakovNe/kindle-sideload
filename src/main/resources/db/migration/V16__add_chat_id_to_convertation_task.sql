-- Where the book arrived. A group chat conversion must be answered in that group, not in a DM
-- with whoever sent it, so the destination outlives the incoming update.
-- Existing rows stay NULL and fall back to the user id, which is the private chat they came from.
alter table convertation_task add column chat_id text;

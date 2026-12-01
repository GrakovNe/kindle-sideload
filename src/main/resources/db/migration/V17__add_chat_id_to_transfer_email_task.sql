-- Same reason as convertation_task.chat_id: the STK acknowledgement belongs in the chat the
-- request came from, which is not necessarily the private chat with the user.
alter table transfer_email_task add column chat_id text;

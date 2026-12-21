CREATE OR REPLACE FUNCTION rotate_notification_telegram_revision() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.telegram_chat_id IS DISTINCT FROM NEW.telegram_chat_id THEN
        NEW.notification_telegram_revision := gen_random_uuid();
    END IF;
    RETURN NEW;
END;
$$;

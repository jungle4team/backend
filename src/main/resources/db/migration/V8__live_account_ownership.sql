ALTER TABLE live_orders ADD FOREIGN KEY (user_id) REFERENCES users(id),
                        ADD FOREIGN KEY (account_id) REFERENCES broker_accounts(id);
ALTER TABLE live_buy_limits ADD FOREIGN KEY (user_id) REFERENCES users(id);

-- Disconnection must not prevent recording later broker responses for existing orders.
CREATE FUNCTION require_live_owner() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM broker_accounts WHERE id = NEW.account_id AND user_id = NEW.user_id
        AND broker = 'KIS' AND NOT is_mock AND disconnected_at IS NULL FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Invalid live account' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER live_order_owner BEFORE INSERT OR UPDATE OF account_id, user_id ON live_orders
FOR EACH ROW EXECUTE FUNCTION require_live_owner();

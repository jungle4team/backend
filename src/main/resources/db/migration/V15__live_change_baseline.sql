-- Never reconstruct a pre-POST baseline from later observations of a legacy change.
ALTER TABLE live_orders ADD COLUMN parent_canceled_before bigint
    CHECK (parent_canceled_before IS NULL OR
           (original_id IS NOT NULL AND state <> 'DRAFT'
            AND parent_canceled_before BETWEEN 0 AND 9223372036854775807 - quantity));

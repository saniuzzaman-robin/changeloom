-- +goose Up
-- Verified third-party article photo extracted by the curator from source OpenGraph/Twitter meta
-- tags. Nullable because not every source provides a valid, loadable HTTPS photo.
ALTER TABLE stories
    ADD COLUMN image_url text,
    ADD COLUMN image_width smallint CHECK (image_width IS NULL OR image_width > 0),
    ADD COLUMN image_height smallint CHECK (image_height IS NULL OR image_height > 0);

-- +goose Down
ALTER TABLE stories
    DROP COLUMN image_height,
    DROP COLUMN image_width,
    DROP COLUMN image_url;

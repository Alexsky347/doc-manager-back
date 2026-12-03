-- Small JPEG preview of images, stored next to the files under .thumbnails/<id>.jpg.
-- null: not made yet, READY: stored, NONE: the image cannot be read (format, size).
ALTER TABLE files ADD COLUMN thumbnail VARCHAR(16);

-- Images still waiting for their thumbnail
CREATE INDEX files_thumbnail_todo ON files (created_at) WHERE thumbnail IS NULL AND category = 'IMAGE';

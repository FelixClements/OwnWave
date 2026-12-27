-- The disc a song is on, from the file's disc tag (issue #178). The Python
-- scan is the only writer. NULL when the tag is missing, and for every file
-- until the next scan reads its tags again (tags.TAGS_VERSION 2).
ALTER TABLE tracks ADD COLUMN disc_number INT;

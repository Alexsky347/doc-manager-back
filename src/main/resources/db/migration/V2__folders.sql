-- Folders of a user, as a tree. parent_id null: at the root.
CREATE TABLE folders (
    id         UUID PRIMARY KEY,
    owner      VARCHAR(255) NOT NULL,
    parent_id  UUID REFERENCES folders (id) ON DELETE CASCADE,
    name       VARCHAR(255) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL,
    updated_at TIMESTAMPTZ  NOT NULL,
    deleted_at TIMESTAMPTZ,             -- set: in the trash
    trashed_by UUID                     -- folder whose deletion trashed this one, null if trashed on its own
);

-- Two folders of the same parent cannot share a name (case-insensitive), outside the trash
CREATE UNIQUE INDEX folders_unique_name
    ON folders (owner, COALESCE(parent_id, '00000000-0000-0000-0000-000000000000'), lower(name))
    WHERE deleted_at IS NULL;
CREATE INDEX folders_owner_parent ON folders (owner, parent_id);

-- Files at the root have no folder. Deleting a folder row (purge) never leaves files behind:
-- they are purged first, ON DELETE SET NULL is only a safety net.
ALTER TABLE files ADD COLUMN folder_id UUID REFERENCES folders (id) ON DELETE SET NULL;
ALTER TABLE files ADD COLUMN trashed_by UUID;
CREATE INDEX files_folder ON files (owner, folder_id);
CREATE INDEX files_trashed_by ON files (trashed_by) WHERE trashed_by IS NOT NULL;

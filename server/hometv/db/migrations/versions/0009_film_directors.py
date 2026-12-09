"""Film directors (TMDB ``credits.crew`` with ``job == "Director"``).

Revision ID: 0009
Revises: 0008
Create Date: 2026-12-09

- new ``film_director`` (film, person, crew order);
- ``film`` gains ``directors_fetched_at`` (nullable): NULL on the films matched before this
  revision, which the next enrichment run backfills. Plain ADD/DROP COLUMN: ``film`` must never be
  batch-recreated (with foreign_keys=ON, dropping it cascades to its files and per-profile rows).
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = "0009"
down_revision: str | None = "0008"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.add_column("film", sa.Column("directors_fetched_at", sa.DateTime(), nullable=True))
    op.create_table(
        "film_director",
        sa.Column("id", sa.Integer(), nullable=False),
        sa.Column("film_id", sa.Integer(), nullable=False),
        sa.Column("person_id", sa.Integer(), nullable=False),
        sa.Column("order", sa.Integer(), nullable=False),
        sa.ForeignKeyConstraint(
            ["film_id"], ["film.id"], name=op.f("fk_film_director_film_id_film"), ondelete="CASCADE"
        ),
        sa.ForeignKeyConstraint(
            ["person_id"],
            ["person.id"],
            name=op.f("fk_film_director_person_id_person"),
            ondelete="CASCADE",
        ),
        sa.PrimaryKeyConstraint("id", name=op.f("pk_film_director")),
    )
    op.create_index(
        "ix_film_director_film_id_order", "film_director", ["film_id", "order"], unique=False
    )
    op.create_index("ix_film_director_person_id", "film_director", ["person_id"], unique=False)


def downgrade() -> None:
    op.drop_index("ix_film_director_person_id", table_name="film_director")
    op.drop_index("ix_film_director_film_id_order", table_name="film_director")
    op.drop_table("film_director")
    op.execute("ALTER TABLE film DROP COLUMN directors_fetched_at")

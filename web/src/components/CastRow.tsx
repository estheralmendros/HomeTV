import { Link } from 'react-router-dom';
import type { CastMember, Director, Image } from '@/api/types';
import { S } from '@/strings.es';
import { Artwork } from './Artwork';
import { initialOf } from './Avatar';
import styles from './CastRow.module.css';
import { Row } from './Row';

interface Credit {
  key: string;
  personId: number;
  name: string;
  /** The line under the name: the character, or "Dirección" for a director. */
  role: string | null;
  image: Image | null;
}

/**
 * "Reparto": a film's directors first ("Dirección"), then the cast. Each member links to the
 * person page (/people/{person_id}). The 96 px photo circle loads `small` only; without a photo
 * (or when it fails) it shows the initial.
 */
export function CastRow({ cast, directors = [] }: { cast: CastMember[]; directors?: Director[] }) {
  const credits: Credit[] = [
    ...directors.map((d, index) => ({
      key: `director:${d.person_id}:${index}`,
      personId: d.person_id,
      name: d.name,
      role: S.film.director,
      image: d.profile_image,
    })),
    ...cast.map((member, index) => ({
      key: `cast:${member.person_id}:${index}`,
      personId: member.person_id,
      name: member.name,
      role: member.character,
      image: member.profile_image,
    })),
  ];
  if (credits.length === 0) return null;
  return (
    <Row title={S.film.cast}>
      {credits.map((credit) => (
        <Link
          key={credit.key}
          to={`/people/${credit.personId}`}
          className={styles.member}
          aria-label={credit.role ? S.film.castMemberLabel(credit.name, credit.role) : credit.name}
        >
          <Artwork
            image={credit.image}
            title={credit.name}
            kind="profile"
            className={styles.photo}
            largeAt2x={false}
            placeholder={
              <span className={styles.initials} aria-hidden="true">
                {initialOf(credit.name)}
              </span>
            }
          />
          <span className={styles.name}>{credit.name}</span>
          {credit.role && <span className={styles.character}>{credit.role}</span>}
        </Link>
      ))}
    </Row>
  );
}

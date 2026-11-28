// Built-in exercises shared with the Android kiosk: packages/catalog/exercises.json (see its README).
// esbuild inlines the JSON into dist/server, so the built server needs no catalog file at runtime;
// `tsx prisma/seed.ts` and the tests read it from the repo. The Docker image gets it as the named
// build context "catalog" (docker-compose.yml), which lands at /catalog.
import catalogFile from '../../../../catalog/exercises.json';

export interface CatalogExercise {
  /** uuidv5(SWONAL_CATALOG_NAMESPACE, key); never changes. */
  id: string;
  /** Stable slug, e.g. "bench-press"; never reused or changed. */
  key: string;
  name: string;
  muscleGroup: string;
  accessory: string;
  recommendedHeight: number;
  recommendedRotation: number;
  recommendedAngle: number;
  /** Acceptable positions; empty = only the recommended value counts. */
  allowedHeights: number[];
  allowedRotations: number[];
  allowedAngles: number[];
  unilateral: boolean;
  notes: string;
  mediaUrl: string;
}

/** Namespace for built-in exercise ids: id = uuidv5(SWONAL_CATALOG_NAMESPACE, key). */
export const SWONAL_CATALOG_NAMESPACE = 'c0a421c4-d8b1-4b97-865f-0030209e4b18';

export const CATALOG_EXERCISES: readonly CatalogExercise[] = catalogFile.exercises;

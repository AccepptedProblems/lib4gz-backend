// Seeds the throwaway Postgres of a local run for Tangerine Fisher's load test: 30 courses, each with one
// teacher and 30 enrolled students, and one quiz of 10 questions per course. Writes a manifest (ids, access
// tokens, every question's key) for play.mjs. Run it through ../fisher-local.sh, which hands it the database
// and the run's own token key:
//
//   FISHER_LOCAL_DB_URL   postgres://postgres:pg@localhost:55432/<db>, refused otherwise
//   FISHER_LOCAL_JWT_KEY  the throwaway key the launcher gave both servers (Base64)
//
//   node seed.mjs --out <manifest.json> [--courses 30] [--students 30]
//   node seed.mjs --out <manifest.json> --courses 1 --students 3 --print-sign-in   # + how to sign in as each account of course 1
//
// --print-sign-in also gives the accounts of course 1 the password below, so the page's own sign-in form lets them
// in (the launcher gives the servers no Google client id, so the Google button cannot work there), and prints their
// usernames, the password and a console line per account that signs a window in without the form.
//
// Idempotent: a second run on the same database adds nothing and writes the same people again, with new tokens.
// Rows are written as the services write them: ids from IdGenerator's shape, times in milliseconds, a course
// created by its teacher with that teacher's ACTIVE TEACHER enrolment, students ACTIVE LEARNER enrolments.

import crypto from 'node:crypto';
import fs from 'node:fs';
import pg from 'pg';

const DB_URL = process.env.FISHER_LOCAL_DB_URL ?? '';
const KEY = process.env.FISHER_LOCAL_JWT_KEY ?? '';
const GUARD = /^postgres:\/\/postgres:pg@localhost:55432\/([A-Za-z_][A-Za-z0-9_]*)$/;

function arg(name, fallback) {
  const i = process.argv.indexOf(`--${name}`);
  return i > 0 ? process.argv[i + 1] : fallback;
}

const m = GUARD.exec(DB_URL);
if (!m || /^(postgres|template\d*)$/.test(m[1])) {
  console.error('seed: refused. FISHER_LOCAL_DB_URL must be postgres://postgres:pg@localhost:55432/<a database of your own>.');
  process.exit(2);
}
if (!KEY) {
  console.error('seed: refused. FISHER_LOCAL_JWT_KEY is not set; run this through scripts/fisher-local.sh.');
  process.exit(2);
}
const OUT = arg('out');
if (!OUT) {
  console.error('seed: --out <manifest.json> is required.');
  process.exit(2);
}
const COURSES = Number(arg('courses', 30));
const STUDENTS = Number(arg('students', 30));
const PRINT_SIGN_IN = process.argv.includes('--print-sign-in');
// A test value for the throwaway database alone (the guard above refuses any other), and its bcrypt hash as
// BCryptPasswordEncoder reads it.
const SIGN_IN_PASSWORD = 'fisher-local-play';
const SIGN_IN_PASSWORD_HASH = '$2y$10$Xr30N9bRj7VP0fRjCyq7GeeSHm5W1V7EEUwb4MHM9/Seb.0paIr4G';

// ---- Ids as IdGenerator makes them: a UUIDv7 in 26 Crockford base32 characters after the prefix ----

const CROCKFORD = '0123456789abcdefghjkmnpqrstvwxyz';

function newId(prefix) {
  const b = crypto.randomBytes(16);
  const ms = BigInt(Date.now());
  for (let i = 0; i < 6; i++) b[i] = Number((ms >> BigInt(8 * (5 - i))) & 0xffn);
  b[6] = 0x70 | (b[6] & 0x0f);
  b[8] = 0x80 | (b[8] & 0x3f);
  let n = BigInt('0x' + b.toString('hex'));
  const chars = new Array(26);
  for (let i = 25; i >= 0; i--) {
    chars[i] = CROCKFORD[Number(n & 31n)];
    n >>= 5n;
  }
  return `${prefix}_${chars.join('')}`;
}

// ---- Access tokens in JwtProvider's shape: claim `user` is the UserResponse, the subject the username ----

const b64url = (buf) => Buffer.from(buf).toString('base64url');

function token(user, role) {
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: 'HS256' };
  const payload = {
    user: {
      id: user.id, username: user.username, email: user.email, name: user.name,
      avatarUrl: null, role, emailVerified: true, googleConnected: false,
    },
    sub: user.username,
    iat: now,
    exp: now + 4 * 3600,   // longer than the server's hour: a load run must not outlive its tokens
  };
  const body = `${b64url(JSON.stringify(header))}.${b64url(JSON.stringify(payload))}`;
  const sig = crypto.createHmac('sha256', Buffer.from(KEY, 'base64')).update(body).digest('base64url');
  return `${body}.${sig}`;
}

// ---- The quiz: 7 hook (choice) and 3 net (fill) questions, mixed ----

const CHOICE_SECONDS = 8;
const FILL_SECONDS = 10;
const QUIZ_TITLE = 'Load test quiz';
const QUESTIONS = [
  { kind: 'CHOICE', text: 'What is 3 + 4?', options: ['5', '6', '7', '8'], correctIndex: 2 },
  { kind: 'CHOICE', text: 'Which one is a fish?', options: ['Cat', 'Tuna', 'Crow', 'Frog'], correctIndex: 1 },
  { kind: 'FILL', text: 'The sky is ___', accepted: ['blue', 'sky blue'] },
  { kind: 'CHOICE', text: 'How many legs has an octopus?', options: ['Six', 'Eight', 'Ten', 'Four'], correctIndex: 1 },
  { kind: 'CHOICE', text: 'Thủ đô của Việt Nam?', options: ['Huế', 'Đà Nẵng', 'Hà Nội', 'Cần Thơ'], correctIndex: 2 },
  { kind: 'FILL', text: 'Thủ đô của Nhật Bản là ___', accepted: ['Tokyo', 'Tô-ki-ô'] },
  { kind: 'CHOICE', text: 'Which is the largest?', options: ['Moon', 'Earth', 'Sun', 'Mars'], correctIndex: 2 },
  { kind: 'CHOICE', text: '10 / 2 = ?', options: ['2', '5', '8', '20'], correctIndex: 1 },
  { kind: 'FILL', text: '2 + 2 = ___', accepted: ['4', 'four'] },
  { kind: 'CHOICE', text: 'Tangerines are…', options: ['Blue', 'Orange', 'Purple', 'Grey'], correctIndex: 1 },
];

const pad = (n) => String(n).padStart(2, '0');

async function main() {
  const client = new pg.Client({ connectionString: DB_URL });
  await client.connect();
  const now = Date.now();
  const rooms = [];
  try {
    await client.query('BEGIN');

    async function person(username, name, roles) {
      const id = newId('usr');
      await client.query(
        `INSERT INTO users (id, email, username, password_hash, name, avatar_url, email_verified, google_id, status, created_at, updated_at, deleted_at)
         VALUES ($1, $2, $3, NULL, $4, NULL, true, NULL, 'ACTIVE', $5, $5, NULL)
         ON CONFLICT (username) DO NOTHING`,
        [id, `${username}@example.test`, username, name, now]
      );
      const row = (await client.query('SELECT id, email, username, name FROM users WHERE username = $1', [username])).rows[0];
      for (const role of roles) {
        await client.query(
          `INSERT INTO user_global_roles (user_id, role) SELECT $1::varchar, $2::varchar
           WHERE NOT EXISTS (SELECT 1 FROM user_global_roles WHERE user_id = $1::varchar AND role = $2::varchar)`,
          [row.id, role]
        );
      }
      return row;
    }

    async function enrol(courseId, userId, role) {
      await client.query(
        `INSERT INTO enrollments (id, course_id, user_id, role, status, joined_at, last_visited_lesson_id, last_visited_at, created_at, updated_at)
         VALUES ($1, $2, $3, $4, 'ACTIVE', $5, NULL, NULL, $5, $5)
         ON CONFLICT (course_id, user_id) DO NOTHING`,
        [newId('enr'), courseId, userId, role, now]
      );
    }

    for (let c = 1; c <= COURSES; c++) {
      const teacher = await person(`fload_t${pad(c)}`, `Teacher ${pad(c)}`, ['USER', 'TEACHER']);
      const code = `90000000${pad(c)}`;
      await client.query(
        `INSERT INTO courses (id, code, title, description, visibility, created_by, settings, created_at, updated_at, deleted_at)
         VALUES ($1, $2, $3, NULL, 'PRIVATE', $4, '{}'::jsonb, $5, $5, NULL)
         ON CONFLICT (code) DO NOTHING`,
        [newId('crs'), code, `Load test course ${pad(c)}`, teacher.id, now]
      );
      const courseId = (await client.query('SELECT id FROM courses WHERE code = $1', [code])).rows[0].id;
      await enrol(courseId, teacher.id, 'TEACHER');

      const students = [];
      for (let s = 1; s <= STUDENTS; s++) {
        // Some names carry Vietnamese letters, as a class's do.
        const name = s % 3 === 0 ? `Học sinh ${pad(c)}-${pad(s)}` : `Student ${pad(c)}-${pad(s)}`;
        const student = await person(`fload_s${pad(c)}_${pad(s)}`, name, ['USER']);
        await enrol(courseId, student.id, 'LEARNER');
        students.push(student);
      }

      let quiz = (await client.query(
        'SELECT id FROM fisher_quizzes WHERE course_id = $1 AND title = $2 AND deleted_at IS NULL ORDER BY created_at LIMIT 1',
        [courseId, QUIZ_TITLE]
      )).rows[0];
      if (!quiz) {
        quiz = { id: newId('fqz') };
        await client.query(
          `INSERT INTO fisher_quizzes (id, course_id, author_id, title, created_at, updated_at, deleted_at)
           VALUES ($1, $2, $3, $4, $5, $5, NULL)`,
          [quiz.id, courseId, teacher.id, QUIZ_TITLE, now]
        );
      }
      const count = Number((await client.query(
        'SELECT count(*) FROM fisher_questions WHERE quiz_id = $1 AND deleted_at IS NULL', [quiz.id]
      )).rows[0].count);
      if (count === 0) {
        for (const [i, q] of QUESTIONS.entries()) {
          // As FisherQuizService stores a draft: trimmed, the other kind's fields empty, placed last.
          await client.query(
            `INSERT INTO fisher_questions (id, quiz_id, course_id, kind, content, options, correct_index, accepted, seconds, order_index, created_at, updated_at, deleted_at)
             VALUES ($1, $2, $3, $4, $5, $6::jsonb, $7, $8::jsonb, $9, $10, $11, $11, NULL)`,
            [
              newId('fqn'), quiz.id, courseId, q.kind, q.text.trim(),
              JSON.stringify(q.kind === 'CHOICE' ? q.options.map((o) => o.trim()) : []),
              q.kind === 'CHOICE' ? q.correctIndex : null,
              JSON.stringify(q.kind === 'FILL' ? q.accepted.map((a) => a.trim()) : []),
              q.kind === 'CHOICE' ? CHOICE_SECONDS : FILL_SECONDS, i, now,
            ]
          );
        }
      }
      const questions = (await client.query(
        `SELECT kind, content, options, correct_index, accepted, seconds FROM fisher_questions
         WHERE quiz_id = $1 AND deleted_at IS NULL ORDER BY order_index`, [quiz.id]
      )).rows.map((r) => ({
        kind: r.kind === 'CHOICE' ? 'choice' : 'fill', text: r.content, options: r.options,
        correctIndex: r.correct_index, accepted: r.accepted, clockMs: r.seconds * 1000,
      }));

      rooms.push({
        courseId,
        quizId: quiz.id,
        teacher: { id: teacher.id, name: teacher.name, token: token(teacher, 'TEACHER') },
        students: students.map((s) => ({ id: s.id, name: s.name, token: token(s, 'USER') })),
        questions,
      });
    }
    if (PRINT_SIGN_IN && rooms.length > 0) {
      const ids = [rooms[0].teacher.id, ...rooms[0].students.map((s) => s.id)];
      await client.query('UPDATE users SET password_hash = $1 WHERE id = ANY($2::varchar[])', [SIGN_IN_PASSWORD_HASH, ids]);
    }
    await client.query('COMMIT');
  } catch (e) {
    await client.query('ROLLBACK');
    throw e;
  } finally {
    await client.end();
  }
  fs.writeFileSync(OUT, JSON.stringify({ seededAt: now, rooms }, null, 1), { mode: 0o600 });
  const people = rooms.reduce((n, r) => n + 1 + r.students.length, 0);
  console.log(`seed: ${rooms.length} courses, ${people} accounts, ${rooms.length} quizzes of ${QUESTIONS.length} questions ` +
    `(${QUESTIONS.filter((q) => q.kind === 'CHOICE').length} hook at ${CHOICE_SECONDS} s, ` +
    `${QUESTIONS.filter((q) => q.kind === 'FILL').length} net at ${FILL_SECONDS} s); manifest written.`);
  if (PRINT_SIGN_IN) printSignIn(rooms[0]);
}

// How to sign in as each account of the room: one console line per account, which replaces the window's session with
// the seeded one and opens the game, then its username and the password for the page's form.
function printSignIn(room) {
  const claims = (tok) => JSON.parse(Buffer.from(tok.split('.')[1], 'base64url').toString());
  const people = [
    { label: `Teacher: ${room.teacher.name} (normal window)`, token: room.teacher.token },
    ...room.students.map((s) => ({ label: `Student: ${s.name} (private window)`, token: s.token })),
  ];
  const line = (tok) => {
    const p = claims(tok);
    const s = {
      access_token: tok, token_expiry: String(p.exp * 1000), user: JSON.stringify(p.user),
      user_name: p.user.name, user_role: p.user.role, user_id: p.user.id,
    };
    return `localStorage.clear(); Object.entries(${JSON.stringify(s)}).forEach(([k, v]) => localStorage.setItem(k, v)); ` +
      `location.href = '/course/${room.courseId}/games/tangerine-fisher';`;
  };
  console.log('\n==== Without the form: paste ONE line into the console of a window on http://localhost:4200 ====');
  for (const p of people) console.log(`\n# ${p.label}\n${line(p.token)}`);
  // last, so it is what the terminal shows
  console.log('\n==== Sign in on http://localhost:4200 with the form (the Google button does not work on this test server) ====\n');
  for (const p of people) console.log(`# ${p.label}\n  username: ${claims(p.token).user.username}   password: ${SIGN_IN_PASSWORD}`);
  console.log('\nThen: the course, Games, Tangerine Fisher.\n');
}

main().catch((e) => {
  console.error('seed failed:', e.message);
  process.exit(1);
});

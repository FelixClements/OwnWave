package auth

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"errors"
	"net/http"
	"net/mail"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/crypto/bcrypt"
)

var (
	ErrUsernameTaken        = errors.New("username taken")
	ErrInvalidCredentials   = errors.New("invalid credentials")
	ErrUnauthorized         = errors.New("unauthorized")
	ErrForbidden            = errors.New("forbidden")
	ErrInvalidInvite        = errors.New("invalid invite")
	ErrRegistrationClosed   = errors.New("registration closed")
	ErrInvalidSetupToken    = errors.New("invalid setup token")
	ErrWeakPassword         = errors.New("password must be at least 8 characters")
	ErrPasswordTooLong      = errors.New("password must be at most 72 bytes")
	ErrInvalidUsername      = errors.New("username must be 1-32 characters: letters, digits, '.', '_' or '-', starting with a letter or digit")
	ErrInvalidEmail         = errors.New("invalid email address")
	ErrInvalidFullName      = errors.New("full name must be at most 100 characters without control characters")
	ErrCannotDeleteSelf     = errors.New("cannot delete own account")
	ErrCannotChangeOwnAdmin = errors.New("cannot change own admin rights")
)

const (
	minPasswordLen = 8
	maxPasswordLen = 72 // bcrypt input limit
	registerLockID = int64(0x4F776E01)

	maxUsernameLen = 32
	// MaxLoginUsernameLen bounds the username a login may name. It is longer
	// than maxUsernameLen so accounts created before that limit can sign in.
	MaxLoginUsernameLen = 64
	maxEmailLen         = 254
	maxFullNameLen      = 100
)

var usernamePattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]*$`)

// NormalizeUsername trims surrounding whitespace, so "admin " and "admin"
// name the same account.
func NormalizeUsername(username string) string {
	return strings.TrimSpace(username)
}

// ValidateUsername checks a normalized username for a new account: ASCII
// letters, digits, '.', '_' and '-', at most 32 characters.
func ValidateUsername(username string) error {
	if username == "" || len(username) > maxUsernameLen || !usernamePattern.MatchString(username) {
		return ErrInvalidUsername
	}
	return nil
}

// NormalizeProfile trims and checks the optional profile fields. Empty
// values clear the field.
func NormalizeProfile(email, fullName string) (string, string, error) {
	email = strings.TrimSpace(email)
	if email != "" {
		if len(email) > maxEmailLen {
			return "", "", ErrInvalidEmail
		}
		addr, err := mail.ParseAddress(email)
		if err != nil || addr.Address != email {
			return "", "", ErrInvalidEmail
		}
	}
	fullName = strings.TrimSpace(fullName)
	if !utf8.ValidString(fullName) || utf8.RuneCountInString(fullName) > maxFullNameLen {
		return "", "", ErrInvalidFullName
	}
	for _, r := range fullName {
		if unicode.IsControl(r) {
			return "", "", ErrInvalidFullName
		}
	}
	return email, fullName, nil
}

var dummyLoginHash []byte

func init() {
	hash, err := bcrypt.GenerateFromPassword([]byte("timing-dummy-password"), bcrypt.DefaultCost)
	if err != nil {
		panic(err)
	}
	dummyLoginHash = hash
}

// User is an authenticated OwnWave account.
type User struct {
	ID           string  `json:"id"`
	Username     string  `json:"username"`
	Email        *string `json:"email"`
	FullName     *string `json:"full_name"`
	IsAdmin      bool    `json:"is_admin"`
	PasswordHash string  `json:"-"`
}

// Invite represents a pending user invitation.
type Invite struct {
	ID        string     `json:"id"`
	Username  *string    `json:"username,omitempty"`
	ExpiresAt time.Time  `json:"expires_at"`
	UsedAt    *time.Time `json:"used_at,omitempty"`
	CreatedAt time.Time  `json:"created_at"`
}

type querier interface {
	QueryRow(ctx context.Context, sql string, args ...any) pgx.Row
	Exec(ctx context.Context, sql string, args ...any) (pgconn.CommandTag, error)
}

// Service handles session auth (opaque tokens stored hashed in Postgres).
type Service struct {
	pool       *pgxpool.Pool
	setupToken string
}

// Option configures a Service.
type Option func(*Service)

// WithSetupToken sets the secret that creating the first (admin) account
// requires. Without it no first account can be created.
func WithSetupToken(token string) Option {
	return func(s *Service) { s.setupToken = strings.TrimSpace(token) }
}

func NewService(pool *pgxpool.Pool, opts ...Option) *Service {
	s := &Service{pool: pool}
	for _, opt := range opts {
		opt(s)
	}
	return s
}

// setupTokenMatches compares the given setup token with the configured one
// in constant time. Hashing first keeps the comparison independent of the
// tokens' lengths. No configured token matches nothing.
func (s *Service) setupTokenMatches(given string) bool {
	if s.setupToken == "" {
		return false
	}
	want := sha256.Sum256([]byte(s.setupToken))
	got := sha256.Sum256([]byte(strings.TrimSpace(given)))
	return subtle.ConstantTimeCompare(want[:], got[:]) == 1
}

func validateCredentials(username, password string) error {
	if err := ValidateUsername(username); err != nil {
		return err
	}
	return validatePassword(password)
}

func validatePassword(password string) error {
	if len(password) < minPasswordLen {
		return ErrWeakPassword
	}
	if len(password) > maxPasswordLen {
		return ErrPasswordTooLong
	}
	return nil
}

// Register creates an account and signs it in. While no account exists, the
// setup token is required and the account becomes the admin; afterwards an
// invite token is required.
func (s *Service) Register(ctx context.Context, username, password, inviteToken, setupToken string) (string, User, error) {
	username = NormalizeUsername(username)
	if err := validateCredentials(username, password); err != nil {
		return "", User{}, err
	}

	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return "", User{}, err
	}
	defer tx.Rollback(ctx)

	if _, err := tx.Exec(ctx, `SELECT pg_advisory_xact_lock($1)`, registerLockID); err != nil {
		return "", User{}, err
	}

	var count int
	if err := tx.QueryRow(ctx, `SELECT COUNT(*) FROM users`).Scan(&count); err != nil {
		return "", User{}, err
	}

	var token string
	var user User
	switch {
	case count == 0:
		if !s.setupTokenMatches(setupToken) {
			return "", User{}, ErrInvalidSetupToken
		}
		token, user, err = s.registerUser(ctx, tx, username, password, true)
	case inviteToken == "":
		return "", User{}, ErrRegistrationClosed
	default:
		token, user, err = s.registerWithInvite(ctx, tx, username, password, inviteToken)
	}
	if err != nil {
		return "", User{}, err
	}
	if err := tx.Commit(ctx); err != nil {
		return "", User{}, err
	}
	return token, user, nil
}

func (s *Service) registerWithInvite(ctx context.Context, q querier, username, password, inviteToken string) (string, User, error) {
	_, presetUsername, err := s.consumeInvite(ctx, q, inviteToken)
	if err != nil {
		return "", User{}, err
	}
	if presetUsername != "" && NormalizeUsername(presetUsername) != username {
		return "", User{}, ErrInvalidInvite
	}
	return s.registerUser(ctx, q, username, password, false)
}

func (s *Service) registerUser(ctx context.Context, q querier, username, password string, isAdmin bool) (string, User, error) {
	hash, err := bcrypt.GenerateFromPassword([]byte(password), bcrypt.DefaultCost)
	if err != nil {
		return "", User{}, err
	}

	userID, err := s.createUser(ctx, q, username, string(hash), isAdmin)
	if err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return "", User{}, ErrUsernameTaken
		}
		return "", User{}, err
	}

	token, err := s.createSession(ctx, q, userID)
	if err != nil {
		return "", User{}, err
	}

	return token, User{ID: userID, Username: username, IsAdmin: isAdmin}, nil
}

func (s *Service) CreateUser(ctx context.Context, username, password string) (User, error) {
	username = NormalizeUsername(username)
	if err := validateCredentials(username, password); err != nil {
		return User{}, err
	}
	hash, err := bcrypt.GenerateFromPassword([]byte(password), bcrypt.DefaultCost)
	if err != nil {
		return User{}, err
	}
	userID, err := s.createUser(ctx, s.pool, username, string(hash), false)
	if err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return User{}, ErrUsernameTaken
		}
		return User{}, err
	}
	return User{ID: userID, Username: username, IsAdmin: false}, nil
}

func (s *Service) CreateInvite(ctx context.Context, adminID string, username *string, ttl time.Duration) (string, Invite, error) {
	if ttl <= 0 {
		ttl = 7 * 24 * time.Hour
	}
	if username != nil {
		preset := NormalizeUsername(*username)
		if preset == "" {
			username = nil
		} else if err := ValidateUsername(preset); err != nil {
			return "", Invite{}, err
		} else {
			username = &preset
		}
	}
	token, err := GenerateToken()
	if err != nil {
		return "", Invite{}, err
	}
	expiresAt := time.Now().Add(ttl)
	var invite Invite
	err = s.pool.QueryRow(ctx, `
		INSERT INTO user_invites (token_hash, username, created_by, expires_at)
		VALUES ($1, $2, $3::uuid, $4)
		RETURNING id::text, username, expires_at, created_at
	`, HashToken(token), username, adminID, expiresAt).Scan(&invite.ID, &invite.Username, &invite.ExpiresAt, &invite.CreatedAt)
	if err != nil {
		return "", Invite{}, err
	}
	return token, invite, nil
}

func (s *Service) consumeInvite(ctx context.Context, q querier, rawToken string) (inviteID, presetUsername string, err error) {
	tokenHash := HashToken(rawToken)
	var username *string
	err = q.QueryRow(ctx, `
		UPDATE user_invites
		SET used_at = NOW()
		WHERE token_hash = $1
		  AND used_at IS NULL
		  AND expires_at > NOW()
		RETURNING id::text, username
	`, tokenHash).Scan(&inviteID, &username)
	if err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return "", "", ErrInvalidInvite
		}
		return "", "", err
	}
	if username != nil {
		presetUsername = *username
	}
	return inviteID, presetUsername, nil
}

func (s *Service) ListUsers(ctx context.Context) ([]User, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT id::text, username, email, full_name, is_admin
		FROM users
		ORDER BY username
	`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	users := make([]User, 0)
	for rows.Next() {
		var u User
		if err := rows.Scan(&u.ID, &u.Username, &u.Email, &u.FullName, &u.IsAdmin); err != nil {
			return nil, err
		}
		users = append(users, u)
	}
	return users, rows.Err()
}

func (s *Service) DeleteUser(ctx context.Context, actorID, targetID string) error {
	if actorID == targetID {
		return ErrCannotDeleteSelf
	}
	tag, err := s.pool.Exec(ctx, `DELETE FROM users WHERE id = $1::uuid`, targetID)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return pgx.ErrNoRows
	}
	return nil
}

// SetAdmin grants or removes admin rights. Admins cannot change their own,
// so at least one admin always remains.
func (s *Service) SetAdmin(ctx context.Context, actorID, targetID string, isAdmin bool) (User, error) {
	if actorID == targetID {
		return User{}, ErrCannotChangeOwnAdmin
	}
	var u User
	err := s.pool.QueryRow(ctx,
		`UPDATE users SET is_admin = $2 WHERE id = $1::uuid RETURNING id::text, username, email, full_name, is_admin`,
		targetID, isAdmin).Scan(&u.ID, &u.Username, &u.Email, &u.FullName, &u.IsAdmin)
	return u, err
}

func (s *Service) Login(ctx context.Context, username, password string) (string, User, error) {
	user, err := s.checkCredentials(ctx, username, password)
	if err != nil {
		return "", User{}, err
	}
	token, err := s.createSession(ctx, s.pool, user.ID)
	if err != nil {
		return "", User{}, err
	}
	return token, user, nil
}

// checkCredentials returns the user (without password hash) when the
// password matches, taking the same time for unknown users.
func (s *Service) checkCredentials(ctx context.Context, username, password string) (User, error) {
	user, err := s.getUserByUsername(ctx, username)
	hash := dummyLoginHash
	found := err == nil
	if found {
		hash = []byte(user.PasswordHash)
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return User{}, err
	}
	if err := bcrypt.CompareHashAndPassword(hash, []byte(password)); err != nil || !found {
		return User{}, ErrInvalidCredentials
	}
	user.PasswordHash = ""
	return user, nil
}

func (s *Service) Logout(ctx context.Context, rawToken string) error {
	if rawToken == "" {
		return ErrUnauthorized
	}
	return s.deleteSession(ctx, HashToken(rawToken))
}

// UserFromRequest returns who sent the request. ErrUnauthorized means they are
// not signed in: there is no token, or no such session (any more). Any other
// error means that this is not known, as when the database cannot be reached;
// answer that with WriteSessionError, never as "not signed in", because the
// apps end their session on a 401.
func (s *Service) UserFromRequest(r *http.Request) (User, error) {
	token := TokenFromRequest(r)
	if token == "" {
		return User{}, ErrUnauthorized
	}
	user, err := s.getUserByTokenHash(r.Context(), HashToken(token))
	if errors.Is(err, pgx.ErrNoRows) {
		return User{}, ErrUnauthorized
	}
	if err != nil {
		return User{}, err
	}
	return user, nil
}

func (s *Service) createSession(ctx context.Context, q querier, userID string) (string, error) {
	token, err := GenerateToken()
	if err != nil {
		return "", err
	}
	expiresAt := time.Now().Add(sessionTTL)
	if err := s.insertSession(ctx, q, userID, HashToken(token), expiresAt); err != nil {
		return "", err
	}
	return token, nil
}

func (s *Service) createUser(ctx context.Context, q querier, username, passwordHash string, isAdmin bool) (string, error) {
	var id string
	err := q.QueryRow(ctx, `
		INSERT INTO users (username, password_hash, is_admin)
		VALUES ($1, $2, $3)
		ON CONFLICT (username) DO NOTHING
		RETURNING id::text
	`, username, passwordHash, isAdmin).Scan(&id)
	return id, err
}

func (s *Service) getUserByUsername(ctx context.Context, username string) (User, error) {
	var u User
	err := s.pool.QueryRow(ctx, `
		SELECT id::text, username, email, full_name, is_admin, password_hash
		FROM users
		WHERE username = $1
	`, username).Scan(&u.ID, &u.Username, &u.Email, &u.FullName, &u.IsAdmin, &u.PasswordHash)
	return u, err
}

func (s *Service) insertSession(ctx context.Context, q querier, userID, tokenHash string, expiresAt time.Time) error {
	_, err := q.Exec(ctx, `
		INSERT INTO sessions (user_id, token_hash, expires_at)
		VALUES ($1::uuid, $2, $3)
	`, userID, tokenHash, expiresAt)
	return err
}

// getUserByTokenHash returns the session's user. At most once per
// touchInterval it records last_used_at and, for device sessions, slides
// the expiry, so a device in use never has to log in again.
func (s *Service) getUserByTokenHash(ctx context.Context, tokenHash string) (User, error) {
	var u User
	err := s.pool.QueryRow(ctx, `
		WITH touched AS (
			UPDATE sessions SET last_used_at = NOW(),
				expires_at = CASE WHEN kind = 'device' THEN NOW() + make_interval(secs => $2) ELSE expires_at END
			WHERE token_hash = $1 AND expires_at > NOW()
			  AND (last_used_at IS NULL OR last_used_at < NOW() - make_interval(secs => $3))
		)
		SELECT u.id::text, u.username, u.email, u.full_name, u.is_admin, u.password_hash
		FROM users u
		JOIN sessions s ON u.id = s.user_id
		WHERE s.token_hash = $1 AND s.expires_at > NOW()
	`, tokenHash, deviceTTL.Seconds(), touchInterval.Seconds()).Scan(&u.ID, &u.Username, &u.Email, &u.FullName, &u.IsAdmin, &u.PasswordHash)
	return u, err
}

func (s *Service) deleteSession(ctx context.Context, tokenHash string) error {
	_, err := s.pool.Exec(ctx, `
		DELETE FROM sessions
		WHERE token_hash = $1
	`, tokenHash)
	return err
}

func (s *Service) ChangePassword(ctx context.Context, user User, currentPassword, newPassword string) (string, error) {
	if err := validatePassword(newPassword); err != nil {
		return "", err
	}
	if err := bcrypt.CompareHashAndPassword([]byte(user.PasswordHash), []byte(currentPassword)); err != nil {
		return "", ErrInvalidCredentials
	}
	hash, err := bcrypt.GenerateFromPassword([]byte(newPassword), bcrypt.DefaultCost)
	if err != nil {
		return "", err
	}
	_, err = s.pool.Exec(ctx, `
		UPDATE users SET password_hash = $2 WHERE id = $1::uuid
	`, user.ID, string(hash))
	if err != nil {
		return "", err
	}
	if _, err := s.pool.Exec(ctx, `DELETE FROM sessions WHERE user_id = $1::uuid`, user.ID); err != nil {
		return "", err
	}
	return s.createSession(ctx, s.pool, user.ID)
}

// PurgeExpired removes expired sessions, cast tokens and invites from PostgreSQL.
func (s *Service) PurgeExpired(ctx context.Context) (int64, error) {
	tag1, err := s.pool.Exec(ctx, `DELETE FROM sessions WHERE expires_at < NOW()`)
	if err != nil {
		return 0, err
	}
	tag2, err := s.pool.Exec(ctx, `DELETE FROM user_invites WHERE expires_at < NOW()`)
	if err != nil {
		return tag1.RowsAffected(), err
	}
	tag3, err := s.pool.Exec(ctx, `DELETE FROM cast_tokens WHERE expires_at < NOW()`)
	if err != nil {
		return tag1.RowsAffected() + tag2.RowsAffected(), err
	}
	return tag1.RowsAffected() + tag2.RowsAffected() + tag3.RowsAffected(), nil
}

// Standalone OpenAI-compatible SSE mock upstream for local gateway load and fault-injection testing.
// Usage: go run scripts/mock-openai-sse.go -listen 127.0.0.1:19090 -model mock-chat -error-every 0
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"strings"
	"sync/atomic"
	"time"
)

type mockUpstream struct {
	model      string
	firstByte  time.Duration
	chunkDelay time.Duration
	chunks     int
	errorEvery uint64
	errorCode  int
	requests   atomic.Uint64
}

type chatRequest struct {
	Model               string            `json:"model"`
	Messages            []json.RawMessage `json:"messages"`
	Stream              bool              `json:"stream"`
	MaxTokens           *int              `json:"max_tokens"`
	MaxCompletionTokens *int              `json:"max_completion_tokens"`
	StreamOptions       struct {
		IncludeUsage bool `json:"include_usage"`
	} `json:"stream_options"`
}

type usage struct {
	Prompt     int `json:"prompt_tokens"`
	Completion int `json:"completion_tokens"`
	Total      int `json:"total_tokens"`
}

func main() {
	mock := &mockUpstream{}
	listen := flag.String("listen", "127.0.0.1:19090", "HTTP listen address")
	flag.StringVar(&mock.model, "model", "mock-chat", "model ID for discovery and completions")
	flag.DurationVar(&mock.firstByte, "first-byte", 150*time.Millisecond, "delay before starting a completion response")
	flag.DurationVar(&mock.chunkDelay, "chunk-delay", 25*time.Millisecond, "delay between generated chunks")
	flag.IntVar(&mock.chunks, "chunks", 16, "generated chunks before applying the request token limit")
	flag.Uint64Var(&mock.errorEvery, "error-every", 0, "fail every Nth valid completion request (0 disables errors)")
	flag.IntVar(&mock.errorCode, "error-code", 429, "injected upstream error (429 or 503)")
	flag.Parse()

	if flag.NArg() != 0 || strings.TrimSpace(mock.model) == "" ||
		mock.firstByte < 0 || mock.chunkDelay < 0 || mock.chunkDelay > time.Hour ||
		mock.chunks < 1 || mock.chunks > 4096 || (mock.errorCode != 429 && mock.errorCode != 503) {
		log.Fatal("invalid mock configuration: see -help")
	}

	routes := http.NewServeMux()
	routes.HandleFunc("GET /health/live", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, http.StatusOK, map[string]string{"status": "UP"})
	})
	routes.HandleFunc("GET /v1/models", mock.models)
	routes.HandleFunc("POST /v1/chat/completions", mock.chat)

	server := &http.Server{
		Addr:              *listen,
		Handler:           routes,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	log.Printf("simulated OpenAI-compatible upstream listening on %s with model %s", server.Addr, mock.model)
	if err := server.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}

func (m *mockUpstream) models(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"object": "list",
		"data": []map[string]any{
			{"id": m.model, "object": "model", "created": 0, "owned_by": "mock"},
		},
	})
}

func (m *mockUpstream) chat(w http.ResponseWriter, r *http.Request) {
	var request chatRequest
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2<<20))
	if err := decoder.Decode(&request); err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			replyError(w, 413, "request_too_large", "Request exceeds 2 MiB.")
		} else {
			replyError(w, 400, "invalid_request", "Expected a JSON chat request.")
		}
		return
	}
	if err := decoder.Decode(new(json.RawMessage)); err != io.EOF {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			replyError(w, 413, "request_too_large", "Request exceeds 2 MiB.")
		} else {
			replyError(w, 400, "invalid_request", "Expected one JSON chat request.")
		}
		return
	}
	if request.Model != m.model {
		replyError(w, 404, "model_not_found", "Use the model returned by /v1/models.")
		return
	}
	if len(request.Messages) == 0 ||
		(request.MaxTokens != nil && *request.MaxTokens < 1) ||
		(request.MaxCompletionTokens != nil && *request.MaxCompletionTokens < 1) {
		replyError(w, 400, "invalid_request", "Provide messages and a positive token limit if supplied.")
		return
	}

	count := m.chunks
	finish := "stop"
	for _, limit := range []*int{request.MaxTokens, request.MaxCompletionTokens} {
		if limit != nil && *limit <= count {
			count = *limit
			finish = "length"
		}
	}
	id := m.requests.Add(1)
	if !wait(r.Context(), m.firstByte) {
		return
	}
	if m.errorEvery > 0 && id%m.errorEvery == 0 {
		w.Header().Set("Retry-After", "1")
		replyError(w, m.errorCode, "mock_upstream_error", "Simulated upstream failure.")
		return
	}

	tokens := usage{Prompt: 32, Completion: count, Total: 32 + count}
	response := map[string]any{
		"id": fmt.Sprintf("chatcmpl-mock-%d", id), "created": time.Now().Unix(),
		"model": m.model,
	}
	if request.Stream {
		m.stream(w, r.Context(), response, count, finish, tokens, request.StreamOptions.IncludeUsage)
		return
	}
	if !wait(r.Context(), time.Duration(count-1)*m.chunkDelay) {
		return
	}
	response["object"] = "chat.completion"
	response["choices"] = []map[string]any{{
		"index": 0, "finish_reason": finish,
		"message": map[string]string{"role": "assistant", "content": strings.TrimSpace(strings.Repeat(" simulated", count))},
	}}
	response["usage"] = tokens
	writeJSON(w, http.StatusOK, response)
}

func (m *mockUpstream) stream(w http.ResponseWriter, ctx context.Context, response map[string]any, count int, finish string, tokens usage, includeUsage bool) {
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("X-Accel-Buffering", "no")
	response["object"] = "chat.completion.chunk"
	if includeUsage {
		response["usage"] = nil
	}
	for index := 0; index < count; index++ {
		if index > 0 && !wait(ctx, m.chunkDelay) {
			return
		}
		delta := map[string]string{"content": " simulated"}
		if index == 0 {
			delta["role"] = "assistant"
			delta["content"] = "simulated"
		}
		response["choices"] = []map[string]any{{"index": 0, "delta": delta, "finish_reason": nil}}
		if writeEvent(w, response) != nil {
			return
		}
	}
	response["choices"] = []map[string]any{{"index": 0, "delta": map[string]any{}, "finish_reason": finish}}
	if writeEvent(w, response) != nil {
		return
	}
	if includeUsage {
		response["choices"] = []any{}
		response["usage"] = tokens
		if writeEvent(w, response) != nil {
			return
		}
	}
	_, _ = io.WriteString(w, "data: [DONE]\n\n")
}

func wait(ctx context.Context, delay time.Duration) bool {
	if delay == 0 {
		return ctx.Err() == nil
	}
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

func writeEvent(w http.ResponseWriter, data map[string]any) error {
	payload, err := json.Marshal(data)
	if err != nil {
		return err
	}
	if _, err := fmt.Fprintf(w, "data: %s\n\n", payload); err != nil {
		return err
	}
	return http.NewResponseController(w).Flush()
}

func writeJSON(w http.ResponseWriter, status int, data any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(data)
}

func replyError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, map[string]any{"error": map[string]string{"code": code, "message": message}})
}

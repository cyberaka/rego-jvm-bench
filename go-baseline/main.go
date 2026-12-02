// Go baseline (contestant A) for rego-jvm-spike.
//
// Uses github.com/open-policy-agent/opa/v1/rego as the OPA library. This is
// the authoritative oracle for the disagreement check — the Java side's
// decisions must match this one byte-for-byte after canonical JSON encoding.
//
// Commands:
//
//	go-baseline eval        - evaluate a single input (stdin or --input)
//	go-baseline export      - stream fixtures/inputs.jsonl -> decisions.jsonl
//	go-baseline bench       - latency benchmark (p50/p95/p99)
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"os"
	"runtime"
	"sort"
	"sync"
	"sync/atomic"
	"time"

	"github.com/open-policy-agent/opa/v1/rego"
)

type fixture struct {
	ID    string                 `json:"id"`
	Rule  string                 `json:"rule"`
	Input map[string]interface{} `json:"input"`
}

// recordAsMap keeps the output's top-level key order alphabetical
// (decision, id, rule). B's Java side uses TreeMap for the same, so A/B
// diff byte-for-byte without either side imposing a struct-specific order.
func recordAsMap(id, rule string, decision interface{}) map[string]interface{} {
	return map[string]interface{}{
		"decision": decision,
		"id":       id,
		"rule":     rule,
	}
}

func mustPreparedQuery(ctx context.Context, policyPath, dataPath string) rego.PreparedEvalQuery {
	r := rego.New(
		rego.Query("data.harborlight.decision"),
		rego.Load([]string{policyPath, dataPath}, nil),
	)
	pq, err := r.PrepareForEval(ctx)
	if err != nil {
		die("PrepareForEval: %v", err)
	}
	return pq
}

func evalOne(ctx context.Context, pq rego.PreparedEvalQuery, input map[string]interface{}) interface{} {
	rs, err := pq.Eval(ctx, rego.EvalInput(input))
	if err != nil {
		die("Eval: %v", err)
	}
	if len(rs) == 0 || len(rs[0].Expressions) == 0 {
		return nil
	}
	return rs[0].Expressions[0].Value
}

// canonicalise the decision tree so A and B produce byte-identical JSON:
// sort every []string in place (sets from rego don't have a defined order;
// we normalise here, not in the policy, so the policy A and B run stays
// identical).
func canonicaliseDecision(v interface{}) {
	m, ok := v.(map[string]interface{})
	if !ok {
		return
	}
	for _, key := range []string{"allowed_rules", "deny_reasons"} {
		if arr, ok := m[key].([]interface{}); ok {
			strs := make([]string, 0, len(arr))
			for _, x := range arr {
				if s, ok := x.(string); ok {
					strs = append(strs, s)
				}
			}
			sort.Strings(strs)
			out := make([]interface{}, len(strs))
			for i, s := range strs {
				out[i] = s
			}
			m[key] = out
		}
	}
}

// canonical JSON: sorted keys (encoding/json's default for map[string]any) plus
// a pre-pass to sort fields we know are rego-set-sourced.
func canonical(v interface{}) []byte {
	canonicaliseDecision(v)
	b, err := json.Marshal(v)
	if err != nil {
		die("marshal: %v", err)
	}
	return b
}

func die(f string, a ...interface{}) {
	fmt.Fprintf(os.Stderr, "A: "+f+"\n", a...)
	os.Exit(1)
}

// -------- eval subcommand --------------------------------------------------

func cmdEval(args []string) {
	fs := flag.NewFlagSet("eval", flag.ExitOnError)
	policy := fs.String("policy", "policy/harborlight.rego", "rego policy file")
	data := fs.String("data", "fixtures/data.80k.json", "data document")
	inputPath := fs.String("input", "", "input JSON file; empty = stdin")
	fs.Parse(args)

	ctx := context.Background()
	pq := mustPreparedQuery(ctx, *policy, *data)

	var r io.Reader = os.Stdin
	if *inputPath != "" {
		f, err := os.Open(*inputPath)
		if err != nil {
			die("open %s: %v", *inputPath, err)
		}
		defer f.Close()
		r = f
	}
	var input map[string]interface{}
	if err := json.NewDecoder(r).Decode(&input); err != nil {
		die("decode input: %v", err)
	}
	decision := evalOne(ctx, pq, input)
	fmt.Println(string(canonical(decision)))
}

// -------- export subcommand ------------------------------------------------

func cmdExport(args []string) {
	fs := flag.NewFlagSet("export", flag.ExitOnError)
	policy := fs.String("policy", "policy/harborlight.rego", "rego policy file")
	data := fs.String("data", "fixtures/data.80k.json", "data document")
	inputs := fs.String("inputs", "fixtures/inputs.jsonl", "fixtures JSONL")
	out := fs.String("out", "", "output JSONL path; - = stdout; empty = decisions.A.jsonl")
	fs.Parse(args)

	ctx := context.Background()
	pq := mustPreparedQuery(ctx, *policy, *data)

	in, err := os.Open(*inputs)
	if err != nil {
		die("open %s: %v", *inputs, err)
	}
	defer in.Close()

	var w io.Writer
	switch *out {
	case "":
		f, err := os.Create("decisions.A.jsonl")
		if err != nil {
			die("create decisions.A.jsonl: %v", err)
		}
		defer f.Close()
		w = f
	case "-":
		w = os.Stdout
	default:
		f, err := os.Create(*out)
		if err != nil {
			die("create %s: %v", *out, err)
		}
		defer f.Close()
		w = f
	}
	bw := bufio.NewWriter(w)
	defer bw.Flush()

	sc := bufio.NewScanner(in)
	sc.Buffer(make([]byte, 0, 64*1024), 10*1024*1024) // generous line size
	count := 0
	var evalNS int64
	start := time.Now()
	for sc.Scan() {
		var fx fixture
		if err := json.Unmarshal(sc.Bytes(), &fx); err != nil {
			die("fixture parse: %v", err)
		}
		t0 := time.Now()
		decision := evalOne(ctx, pq, fx.Input)
		evalNS += time.Since(t0).Nanoseconds()
		canonicaliseDecision(decision)
		rec := recordAsMap(fx.ID, fx.Rule, decision)
		b, _ := json.Marshal(rec)
		bw.Write(b)
		bw.WriteByte('\n')
		count++
	}
	if err := sc.Err(); err != nil {
		die("scan: %v", err)
	}
	wall := time.Since(start)
	// Split wall vs pure-eval so the comparison against B is apples-to-apples.
	// Use `bench` for the authoritative latency numbers; export's wall includes
	// JSON scan + marshal + disk I/O.
	evalWall := time.Duration(evalNS)
	fmt.Fprintf(os.Stderr,
		"A: exported %d decisions  wall=%v (%.1f/s)  eval=%v (%.1f eval/s pure)\n",
		count, wall, float64(count)/wall.Seconds(),
		evalWall, float64(count)/evalWall.Seconds())
}

// -------- bench subcommand -------------------------------------------------

func cmdBench(args []string) {
	fs := flag.NewFlagSet("bench", flag.ExitOnError)
	policy := fs.String("policy", "policy/harborlight.rego", "rego policy file")
	data := fs.String("data", "fixtures/data.80k.json", "data document")
	inputs := fs.String("inputs", "fixtures/inputs.jsonl", "fixtures JSONL")
	warmup := fs.Int("warmup", 2_000, "warm-up calls (discarded)")
	calls := fs.Int("calls", 200_000, "measured calls (single-thread)")
	workers := fs.Int("workers", 0, "concurrent workers; 0 = single-thread only; -1 = NCPU")
	fs.Parse(args)

	ctx := context.Background()
	pq := mustPreparedQuery(ctx, *policy, *data)

	fixtures := loadFixtures(*inputs)
	if len(fixtures) == 0 {
		die("no fixtures loaded from %s", *inputs)
	}

	// Warm-up
	for i := 0; i < *warmup; i++ {
		_ = evalOne(ctx, pq, fixtures[i%len(fixtures)].Input)
	}

	// Single-thread measured
	fmt.Println("# config: single_thread")
	benchSingle(ctx, pq, fixtures, *calls)

	// Optional concurrent
	if *workers != 0 {
		n := *workers
		if n < 0 {
			n = runtime.NumCPU()
		}
		fmt.Printf("# config: concurrent_%d\n", n)
		benchConcurrent(ctx, pq, fixtures, *calls, n)
	}
}

func loadFixtures(path string) []fixture {
	f, err := os.Open(path)
	if err != nil {
		die("open %s: %v", path, err)
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 0, 64*1024), 10*1024*1024)
	out := make([]fixture, 0, 13_000)
	for sc.Scan() {
		var fx fixture
		if err := json.Unmarshal(sc.Bytes(), &fx); err != nil {
			die("fixture parse: %v", err)
		}
		out = append(out, fx)
	}
	return out
}

func benchSingle(ctx context.Context, pq rego.PreparedEvalQuery, fixtures []fixture, calls int) {
	lat := make([]time.Duration, calls)
	start := time.Now()
	for i := 0; i < calls; i++ {
		t0 := time.Now()
		_ = evalOne(ctx, pq, fixtures[i%len(fixtures)].Input)
		lat[i] = time.Since(t0)
	}
	elapsed := time.Since(start)
	reportLat(lat, elapsed)
}

func benchConcurrent(ctx context.Context, pq rego.PreparedEvalQuery, fixtures []fixture, calls, workers int) {
	lat := make([]time.Duration, calls)
	var idx int64
	var wg sync.WaitGroup
	start := time.Now()
	for w := 0; w < workers; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				i := atomic.AddInt64(&idx, 1) - 1
				if int(i) >= calls {
					return
				}
				t0 := time.Now()
				_ = evalOne(ctx, pq, fixtures[int(i)%len(fixtures)].Input)
				lat[i] = time.Since(t0)
			}
		}()
	}
	wg.Wait()
	elapsed := time.Since(start)
	reportLat(lat, elapsed)
}

func reportLat(lat []time.Duration, wall time.Duration) {
	// Nanoseconds for percentile math.
	ns := make([]int64, len(lat))
	for i, d := range lat {
		ns[i] = d.Nanoseconds()
	}
	sort.Slice(ns, func(i, j int) bool { return ns[i] < ns[j] })
	p := func(q float64) time.Duration {
		idx := int(float64(len(ns)-1) * q)
		return time.Duration(ns[idx])
	}
	fmt.Printf("calls=%d wall=%v throughput=%.1f/s p50=%v p95=%v p99=%v p999=%v\n",
		len(ns), wall,
		float64(len(ns))/wall.Seconds(),
		p(0.50), p(0.95), p(0.99), p(0.999),
	)
}

// -------- main -------------------------------------------------------------

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: go-baseline <eval|export|bench> [flags]")
		os.Exit(2)
	}
	switch os.Args[1] {
	case "eval":
		cmdEval(os.Args[2:])
	case "export":
		cmdExport(os.Args[2:])
	case "bench":
		cmdBench(os.Args[2:])
	default:
		fmt.Fprintf(os.Stderr, "unknown subcommand %q\n", os.Args[1])
		os.Exit(2)
	}
}

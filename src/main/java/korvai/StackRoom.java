package korvai;

/**
 * Reserves stack. A recursion of many small calls would do too, but the processor only foresees the last 16 or so returns,
 * and each of the others costs as much as a hundred instructions. So these are few calls with frames that are large.
 */
final class StackRoom {
    /** Always 0, but no compiler can know that. */
    private static volatile long zero = System.nanoTime() == 0 ? 1 : 0;

    private StackRoom() { }

    /**
     * Overflows the stack now if [frames] large ones do not fit. One takes about 1 KB where this is compiled, and 2 KB in the
     * JVM's interpreter, where whatever needs the room has larger frames as well.
     *
     * Each has values of its own that it may need after the call. If it passed them on, or could make them again, a compiler
     * that puts several calls into one frame would need no more room for those than for one.
     */
    static long ensure(int frames) {
        if (frames == 0) return zero;
        long
            v0 = zero, v1 = zero, v2 = zero, v3 = zero, v4 = zero, v5 = zero, v6 = zero, v7 = zero, v8 = zero,
            v9 = zero, v10 = zero, v11 = zero, v12 = zero, v13 = zero, v14 = zero, v15 = zero, v16 = zero, v17 = zero,
            v18 = zero, v19 = zero, v20 = zero, v21 = zero, v22 = zero, v23 = zero, v24 = zero, v25 = zero,
            v26 = zero, v27 = zero, v28 = zero, v29 = zero, v30 = zero, v31 = zero, v32 = zero, v33 = zero,
            v34 = zero, v35 = zero, v36 = zero, v37 = zero, v38 = zero, v39 = zero, v40 = zero, v41 = zero,
            v42 = zero, v43 = zero, v44 = zero, v45 = zero, v46 = zero, v47 = zero, v48 = zero, v49 = zero,
            v50 = zero, v51 = zero, v52 = zero, v53 = zero, v54 = zero, v55 = zero, v56 = zero, v57 = zero,
            v58 = zero, v59 = zero, v60 = zero, v61 = zero, v62 = zero, v63 = zero, v64 = zero, v65 = zero,
            v66 = zero, v67 = zero, v68 = zero, v69 = zero, v70 = zero, v71 = zero, v72 = zero, v73 = zero,
            v74 = zero, v75 = zero, v76 = zero, v77 = zero, v78 = zero, v79 = zero, v80 = zero, v81 = zero,
            v82 = zero, v83 = zero, v84 = zero, v85 = zero, v86 = zero, v87 = zero, v88 = zero, v89 = zero,
            v90 = zero, v91 = zero, v92 = zero, v93 = zero, v94 = zero, v95 = zero, v96 = zero, v97 = zero,
            v98 = zero, v99 = zero, v100 = zero, v101 = zero, v102 = zero, v103 = zero, v104 = zero, v105 = zero,
            v106 = zero, v107 = zero, v108 = zero, v109 = zero, v110 = zero, v111 = zero, v112 = zero, v113 = zero,
            v114 = zero, v115 = zero, v116 = zero, v117 = zero, v118 = zero, v119 = zero, v120 = zero, v121 = zero,
            v122 = zero, v123 = zero, v124 = zero;
        long below = ensure(frames - 1);
        if (below == 0) return 0;
        return
            v0 + v1 + v2 + v3 + v4 + v5 + v6 + v7 + v8 + v9 + v10 + v11 + v12 + v13 + v14 + v15 + v16 + v17 + v18 +
            v19 + v20 + v21 + v22 + v23 + v24 + v25 + v26 + v27 + v28 + v29 + v30 + v31 + v32 + v33 + v34 + v35 +
            v36 + v37 + v38 + v39 + v40 + v41 + v42 + v43 + v44 + v45 + v46 + v47 + v48 + v49 + v50 + v51 + v52 +
            v53 + v54 + v55 + v56 + v57 + v58 + v59 + v60 + v61 + v62 + v63 + v64 + v65 + v66 + v67 + v68 + v69 +
            v70 + v71 + v72 + v73 + v74 + v75 + v76 + v77 + v78 + v79 + v80 + v81 + v82 + v83 + v84 + v85 + v86 +
            v87 + v88 + v89 + v90 + v91 + v92 + v93 + v94 + v95 + v96 + v97 + v98 + v99 + v100 + v101 + v102 + v103 +
            v104 + v105 + v106 + v107 + v108 + v109 + v110 + v111 + v112 + v113 + v114 + v115 + v116 + v117 + v118 +
            v119 + v120 + v121 + v122 + v123 + v124;
    }
}

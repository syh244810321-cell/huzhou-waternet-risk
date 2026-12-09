-- Synthetic data for UI walkthroughs. Coordinates illustrate a fictional network.
WITH synthetic AS (
    SELECT i, 111.0 + (i % 6) * 0.004 AS x, 30.0 + ((i - 1) / 6) * 0.004 AS y,
           32 + (i * 13) % 57 AS score, 15 + (i * 7) % 44 AS age,
           CASE WHEN i % 2 = 0 THEN 'Cast Iron' ELSE 'Ductile Iron' END AS pipe_material
    FROM generate_series(1, 24) AS ids(i)
)
INSERT INTO risk_pipe (
    pipe_id, pipe_no, road, material, diameter_mm, age_years, install_year,
    depth_m, pressure_mpa, flow_lps, velocity_ms, original_risk, rule_score,
    risk_level, historical_accidents, burst_2024_count, source_attributes, geom
)
SELECT i, 'DEMO-' || lpad(i::text, 3, '0'), '演示道路 ' || (1 + (i - 1) / 6),
       pipe_material, 300 + (i % 4) * 100, age, 2024 - age,
       1.5, 0.36 + i * 0.01, 12 + i, 0.45, score, score,
       CASE WHEN score >= 75 THEN '高风险' WHEN score >= 60 THEN '较高风险'
            WHEN score >= 45 THEN '中风险' ELSE '低风险' END,
       CASE WHEN i % 6 = 0 THEN 1 ELSE 0 END, CASE WHEN i % 6 = 0 THEN 1 ELSE 0 END,
       jsonb_build_object('BH', 'DEMO-' || lpad(i::text, 3, '0'), 'GJ', 300 + (i % 4) * 100,
                          'CL', pipe_material, 'PIPEAGE', age, 'JSNF', 2024 - age,
                          'PRESS', 0.36 + i * 0.01, 'FLOW', 12 + i, 'ACCID', CASE WHEN i % 6 = 0 THEN 1 ELSE 0 END,
                          'BURDEP', 1.5, 'QDMS', 1.4, 'ZDMS', 1.6, 'ISSUB', 0),
       ST_SetSRID(ST_MakeLine(ST_MakePoint(x, y), ST_MakePoint(x + 0.004, y + (i % 3) * 0.001)), 4490)
FROM synthetic;

INSERT INTO risk_burst_event (event_no, pipe_id, burst_date, road, material, diameter_mm, source_note)
SELECT row_number() OVER (ORDER BY pipe_id), pipe_id, DATE '2024-06-01' + pipe_id::int,
       road, material, diameter_mm, '公开项目合成样例'
FROM risk_pipe WHERE burst_2024_count > 0;

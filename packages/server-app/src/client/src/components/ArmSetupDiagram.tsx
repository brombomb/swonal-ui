import React from 'react';
import type { Exercise } from '../types';
import {
  armDiagramHeaderText,
  ArmPartStatus,
  ArmPositionsInput,
  buildWebArmDiagram,
  fanCanvasAngle,
  rotationDegrees,
  shouldShowArmNumericLabels,
} from '../utils/armSetupDiagram';

interface ArmSetupDiagramProps {
  exercise: Exercise;
  armPositions: ArmPositionsInput | null | undefined;
  accessoryLabel?: string;
  compact?: boolean;
  diagramShown?: boolean;
}

function statusStroke(status: ArmPartStatus): string {
  if (status === 'in_set') return '#34D399';
  if (status === 'adjust') return '#FBBF24';
  return 'currentColor';
}

function rayEnd(x: number, y: number, angleDeg: number, len: number): [number, number] {
  const rad = (angleDeg * Math.PI) / 180;
  return [x + len * Math.cos(rad), y + len * Math.sin(rad)];
}

/**
 * Visual arm-setup diagram (front view of rails + left/right rotation fans), mirroring Android Kiosk's
 * `ArmSetupDiagramView`. Hides redundant `H# R# A#` text numbers whenever [diagramShown] is true,
 * showing the text fallback only if [diagramShown] is false.
 */
export const ArmSetupDiagram: React.FC<ArmSetupDiagramProps> = ({
  exercise,
  armPositions,
  accessoryLabel,
  compact = false,
  diagramShown = true,
}) => {
  const model = buildWebArmDiagram(exercise, armPositions);
  const header = armDiagramHeaderText(model.aligned, model.targetText, diagramShown);
  const showNumbers = shouldShowArmNumericLabels(diagramShown);

  const ariaLabel = `Arm setup. ${model.aligned ? 'Arms set' : 'Adjust arms'}. Target ${model.targetText}. Left H${model.left.height} R${model.left.rotation} A${model.left.angle}. Right H${model.right.height} R${model.right.rotation} A${model.right.angle}.`;

  if (showNumbers) {
    return (
      <div className="flex flex-col items-center gap-1 text-center font-mono" aria-label={ariaLabel}>
        <span className="text-xs font-extrabold tracking-wider uppercase">{header}</span>
        <span className="text-2xl font-black">{model.targetText}</span>
        <span className="flex gap-5 text-xs tabular-nums opacity-85">
          <span>L · H{model.left.height} R{model.left.rotation} A{model.left.angle}</span>
          <span>R · H{model.right.height} R{model.right.rotation} A{model.right.angle}</span>
        </span>
      </div>
    );
  }

  const w = 260;
  const h = compact ? 74 : 112;
  const cx = w / 2;
  const railLeftX = cx - 22;
  const railRightX = cx + 22;
  const railTopY = compact ? 16 : 24;
  const railBottomY = compact ? 62 : 94;
  const armLen = compact ? 18 : 24;
  const fanR = compact ? 14 : 19;
  const wallY = compact ? 28 : 42;
  const fanLeftX = 48;
  const fanRightX = w - 48;

  const yFor = (frac: number) => railBottomY - frac * (railBottomY - railTopY);

  const renderSide = (side: typeof model.left, railX: number, fanX: number, isLeft: boolean) => {
    const gy = yFor(model.recommendedHeightFraction);
    const ghostAngle = isLeft ? 90 + model.recommendedAngleDeg : 90 - model.recommendedAngleDeg;
    const [gx2, gy2] = rayEnd(railX, gy, ghostAngle, armLen);

    const cy = yFor(side.heightFraction);
    const liveAngle = isLeft ? 90 + side.angleDeg : 90 - side.angleDeg;
    const [lx2, ly2] = rayEnd(railX, cy, liveAngle, side.angle === 0 ? armLen * 0.55 : armLen);

    const outward = isLeft ? -1 : 1;
    const [fLiveX, fLiveY] = rayEnd(fanX, wallY, fanCanvasAngle(side.rotationDeg, isLeft), fanR);

    return (
      <g key={isLeft ? 'left' : 'right'}>
        {/* Rail */}
        <line x1={railX} y1={railTopY} x2={railX} y2={railBottomY} stroke="currentColor" strokeOpacity={0.35} strokeWidth={3} strokeLinecap="round" />
        {/* Allowed height ticks */}
        {model.targetHeightFractions.map((f, i) => (
          <line key={i} x1={railX - 7} y1={yFor(f)} x2={railX + 7} y2={yFor(f)} stroke="currentColor" strokeOpacity={0.22} strokeWidth={3.5} strokeLinecap="round" />
        ))}
        {/* Ghost arm */}
        <line x1={railX} y1={gy} x2={gx2} y2={gy2} stroke="currentColor" strokeOpacity={0.22} strokeWidth={7} strokeLinecap="round" />
        {/* Live arm */}
        <line x1={railX} y1={cy} x2={lx2} y2={ly2} stroke={statusStroke(side.angleStatus)} strokeWidth={5.5} strokeLinecap="round" />
        <circle cx={railX} cy={cy} r={6} fill={statusStroke(side.heightStatus)} />

        {/* Rotation fan */}
        <line x1={fanX - outward * 6} y1={wallY} x2={fanX + outward * (fanR + 4)} y2={wallY} stroke="currentColor" strokeOpacity={0.35} strokeWidth={2} strokeLinecap="round" />
        {[1, 2, 3, 4, 5, 6].map((r) => {
          const [dx, dy] = rayEnd(fanX, wallY, fanCanvasAngle(rotationDegrees(r), isLeft), fanR);
          return <circle key={r} cx={dx} cy={dy} r={1.5} fill="currentColor" fillOpacity={0.45} />;
        })}
        {model.targetRotationDegs.map((deg, i) => {
          const [tx, ty] = rayEnd(fanX, wallY, fanCanvasAngle(deg, isLeft), fanR);
          return <line key={i} x1={fanX} y1={wallY} x2={tx} y2={ty} stroke="currentColor" strokeOpacity={0.22} strokeWidth={5} strokeLinecap="round" />;
        })}
        <line x1={fanX} y1={wallY} x2={fLiveX} y2={fLiveY} stroke={statusStroke(side.rotationStatus)} strokeWidth={4} strokeLinecap="round" />
        <circle cx={fanX} cy={wallY} r={2.5} fill="currentColor" fillOpacity={0.75} />

        {/* Side status label only (no H/R/A numeric codes) */}
        {!compact && (
          <text
            x={isLeft ? 42 : w - 42}
            y={h - 10}
            textAnchor="middle"
            fontSize="10"
            fontWeight="700"
            fontFamily="monospace"
            fill={side.matched ? '#34D399' : 'currentColor'}
            fillOpacity={side.matched ? 1 : 0.65}
          >
            {isLeft ? (side.matched ? 'L SET' : 'L') : side.matched ? 'R SET' : 'R'}
          </text>
        )}
      </g>
    );
  };

  return (
    <div className="w-full h-full flex flex-col items-center justify-center" role="img" aria-label={ariaLabel}>
      {!compact && (
        <span className="text-xs font-mono font-extrabold tracking-wider uppercase mb-1">
          {header}
          {accessoryLabel ? ` · ${accessoryLabel}` : ''}
        </span>
      )}
      <svg
        viewBox={`0 0 ${w} ${h}`}
        className={compact ? 'w-32 h-11' : 'w-full max-w-[300px] flex-1 min-h-0'}
        aria-hidden="true"
      >
        <rect
          x={railLeftX + 5}
          y={railTopY - 4}
          width={railRightX - railLeftX - 10}
          height={railBottomY - railTopY + 8}
          rx={5}
          fill="currentColor"
          fillOpacity={0.07}
        />
        {renderSide(model.left, railLeftX, fanLeftX, true)}
        {renderSide(model.right, railRightX, fanRightX, false)}
      </svg>
    </div>
  );
};

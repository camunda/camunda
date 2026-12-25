/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import { FC } from "react";
import { Controller, useForm } from "react-hook-form";
import { FormModal, UseEntityModalProps } from "src/components/modalV2";
import useTranslate from "src/utility/localization";
import { beautify, isValid } from "src/utility/components/editor/jsonUtils.ts";
import JSONEditor from "src/components/formV2/JSONEditor.tsx";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { clusterVariableMutations } from "src/utility/api/cluster-variables/mutations";
import { clusterVariableQueries } from "src/utility/api/cluster-variables/queries";
import { useNotifications } from "src/components/notifications";
import type { ClusterVariable } from "@camunda/camunda-api-zod-schemas/8.10";

type FormData = {
  value: string;
};

const EditModal: FC<UseEntityModalProps<ClusterVariable>> = ({
  open,
  onClose,
  onSuccess,
  entity: clusterVariable,
}) => {
  const { t } = useTranslate("clusterVariables");
  const { enqueueNotification } = useNotifications();
  const qc = useQueryClient();
  const {
    data: storedClusterVariable,
    error: loadError,
    isSuccess: isStoredClusterVariableLoaded,
    isFetching: isStoredClusterVariableRefetching,
  } = useQuery(
    clusterVariableQueries.detail({
      scope: clusterVariable.scope,
      tenantId: clusterVariable.tenantId,
      name: clusterVariable.name,
    }),
  );
  const freshClusterVariable =
    isStoredClusterVariableLoaded && !isStoredClusterVariableRefetching
      ? storedClusterVariable
      : undefined;
  const {
    mutate,
    isPending: loading,
    error,
  } = useMutation(clusterVariableMutations.update(qc));
  const initialValue = beautify(clusterVariable.value);

  const {
    control,
    handleSubmit,
    watch,
    formState: { isValid: isFormValid },
  } = useForm<FormData>({
    defaultValues: {
      value: initialValue,
    },
    mode: "all",
  });

  const currentValue = watch("value");
  const hasChanged = currentValue !== initialValue;
  const isSubmitDisabled = !isFormValid || !hasChanged || !freshClusterVariable;

  const handleSave = (data: FormData) => {
    if (!freshClusterVariable) {
      return;
    }

    mutate(
      {
        name: clusterVariable.name,
        scope: clusterVariable.scope,
        tenantId: clusterVariable.tenantId,
        value: JSON.parse(data.value.trim()),
        metadata: freshClusterVariable.metadata,
      },
      {
        onSuccess: () => {
          enqueueNotification({
            kind: "success",
            title: t("clusterVariableUpdated"),
            subtitle: t("clusterVariableUpdatedSuccessfully", {
              name: clusterVariable.name,
            }),
          });
          onSuccess();
        },
      },
    );
  };

  return (
    <FormModal
      open={open}
      onClose={onClose}
      headline={t("editClusterVariable", { name: clusterVariable.name })}
      onSubmit={handleSubmit(handleSave)}
      confirmLabel={t("save")}
      submitDisabled={isSubmitDisabled}
      loading={loading}
      loadingDescription={t("updatingClusterVariable")}
      error={error ?? loadError}
    >
      <Controller
        name="value"
        control={control}
        rules={{
          validate: (value) => {
            if (!value || !value.trim()) {
              return t("clusterVariableValueRequired");
            } else if (!isValid(value.trim())) {
              return t("clusterVariableValueInvalid");
            }

            return true;
          },
        }}
        render={({ field, fieldState }) => (
          <JSONEditor
            {...field}
            label={t("clusterVariableDetailsValue")}
            errors={fieldState.error?.message}
            beautify
            autoFocus
          />
        )}
      />
    </FormModal>
  );
};

export default EditModal;

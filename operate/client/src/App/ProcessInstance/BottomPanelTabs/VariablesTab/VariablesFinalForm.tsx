/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Form as ReactFinalForm} from 'react-final-form';
import {useMemo} from 'react';
import {type VariableFormValues} from 'modules/types/variables';

import arrayMutators from 'final-form-arrays';
import {VariablesForm} from './VariablesForm';
import {useProcessInstancePageParams} from 'App/ProcessInstance/useProcessInstancePageParams';
import {useElementInstanceVariables} from 'modules/mutations/elementInstances/useElementInstanceVariables';
import {modificationsStore} from 'modules/stores/modifications';

type Props = {
  scopeKey: string;
};

const VariablesFinalForm: React.FC<Props> = ({scopeKey}) => {
  const {processInstanceId = ''} = useProcessInstancePageParams();
  const {mutateAsync: mutateAsyncVariables} = useElementInstanceVariables(
    scopeKey,
    processInstanceId,
  );

  const initialValues = useMemo(() => {
    if (!modificationsStore.isModificationModeEnabled) {
      return {};
    }
    const addVariableModifications =
      modificationsStore.getAddVariableModifications(scopeKey);
    if (addVariableModifications.length === 0) {
      return {};
    }
    return {
      newVariables: addVariableModifications,
    };
  }, [scopeKey]);

  return (
    <ReactFinalForm<VariableFormValues>
      mutators={{
        ...arrayMutators,
        triggerValidation(fieldsToValidate: string[], state, {changeValue}) {
          fieldsToValidate.forEach((fieldName) => {
            changeValue(state, fieldName, (n) => n);
          });
        },
      }}
      key={scopeKey}
      initialValues={initialValues}
      render={(props) => <VariablesForm {...props} />}
      onSubmit={async (values, form) => {
        const {initialValues} = form.getState();
        const {name, value} = values;
        const variableKey = initialValues?.variableKey;

        await mutateAsyncVariables(
          {
            name,
            value: JSON.stringify(JSON.parse(value)),
            variableKey,
            isNewVariable: initialValues?.name === '',
          },
          {
            onSettled: () => {
              form.reset({});
            },
          },
        ).catch(() => void 0);
      }}
    />
  );
};

export {VariablesFinalForm};
